package heapmapper.frontend

import heapmapper.cpg.CpgNode
import heapmapper.cpg.CpgSlice
import heapmapper.cpg.DeclarationFacts
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.CpgPathElement
import heapmapper.extractor.CpgPathExtractor
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.extractor.CpgToPathTranslator
import heapmapper.extractor.EntryPointerSymbolResolver
import heapmapper.extractor.ExtractedCpgPath
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.UnsupportedCpgTranslationException
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Stepwise

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

import static heapmapper.cpg.DeclarationFacts.Status.AVAILABLE
import static heapmapper.cpg.DeclarationFacts.Status.UNAVAILABLE
import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.extractor.ExtractedCpgPath.Declaration.Storage.AUTOMATIC
import static heapmapper.extractor.ExtractedCpgPath.Declaration.Storage.STATIC

@Stepwise
@Requires({ System.getProperty("heapmapper.joern.cli") != null &&
    Files.isExecutable(Path.of("/usr/bin/clang")) })
class ClangDeclarationSpec extends Specification {

    private static final String FIXTURES = "src/test/resources/frontend/pointer-initialization/"
    private static final Duration LIMIT = Duration.ofSeconds(30)

    @Shared
    CountingReader reader

    @Shared
    JoernSourceFrontend frontend

    @Shared
    Map<Path, JoernSourceSession> sessions = [:]

    def setupSpec() {
        reader = new CountingReader(new ClangDeclarations("/usr/bin/clang", LIMIT, 64L << 20))
        frontend = frontend(reader)
    }

    def cleanupSpec() {
        sessions.values().each { it.close() }
    }

    def "an automatic local pointer #kind is generated with the declaration facts of Clang"() {
        given:
        def run = prepare(file, function, line, column)

        expect:
        run.facts.status() == AVAILABLE
        run.failure == null
        run.generation.status() == TestDataGenerationResult.Status.SUCCESS
        run.translated.document().operations().findAll { it instanceof PathOperation.Declare } == declared
        declared.every { storageOf(run, it.var()) == AUTOMATIC }
        reader.calls[run.source] == 1
        run.facts.elapsed() > Duration.ZERO
        ((TestDataGenerationResult.Success) withoutFacts(run)).testData() ==
                ((TestDataGenerationResult.Success) run.generation).testData()

        where:
        kind                              | file                                      | function                       | line | column | declared
        "without an initializer"          | "examples/source/local_uninitialized.c"    | "inspect_local_uninitialized" | 15   | 11     | [new PathOperation.Declare("current", new PointerValue.UninitializedPtr())]
        "initialized with NULL"           | FIXTURES + "decl_null_init.c"             | "inspect_null_init"            | 18   | 11     | [new PathOperation.Declare("current", new PointerValue.NullPtr())]
        "initialized with a zero literal" | "examples/source/local_zero.c"            | "inspect_local_zero"           | 19   | 11     | [new PathOperation.Declare("current", new PointerValue.NullPtr())]
        "initialized from the parameter"  | FIXTURES + "decl_parameter_init.c"        | "inspect_parameter_init"       | 15   | 11     | [new PathOperation.Declare("alias", new PointerValue.UnknownPtr()), new PathOperation.Declare("copy", new PointerValue.UnknownPtr())]
        "initialized from a field"        | "examples/source/local_reassign.c"        | "inspect_local_reassign"       | 15   | 11     | [new PathOperation.Declare("current", new PointerValue.UnknownPtr())]
    }

    def "an automatic local pointer initialized with NULL and read before any assignment is analysed, not refused"() {
        given:
        def run = prepare(FIXTURES + "decl_auto_null_read.c", "inspect_auto_null_read", 14, 15)

        expect:
        run.failure == null
        storageOf(run, "current") == AUTOMATIC
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", new PointerValue.NullPtr()),
            new PathOperation.Assign("current", "NULL"),
            new PathOperation.Constraint("current != NULL"),
            new PathOperation.Deref("current.value")
        ]
        run.generation.status() == TestDataGenerationResult.Status.UNSAT
        run.generation.reason() == TestDataGenerationResult.FailureReason.INFEASIBLE_PATH
    }

    def "a static local pointer assigned before its first read is declared unknown and generated"() {
        given:
        def run = prepare(FIXTURES + "decl_static.c", "inspect_static_local", 18, 11)

        expect:
        run.failure == null
        storageOf(run, "cached") == STATIC
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("cached", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("cached", "head.next"),
            new PathOperation.Constraint("cached != NULL"),
            new PathOperation.Deref("cached.value")
        ]
        run.generation.status() == TestDataGenerationResult.Status.SUCCESS
        ((TestDataGenerationResult.Success) withoutFacts(run)).testData() ==
                ((TestDataGenerationResult.Success) run.generation).testData()
    }

    def "a static local pointer #kind read before any statement assignment is refused as depending on earlier calls"() {
        given:
        def run = prepare(file, function, 14, 15)

        expect:
        run.facts.status() == AVAILABLE
        storageOf(run, name) == STATIC
        run.translated == null
        run.failure.reason() == UnsupportedCpgTranslationException.Reason.UNDETERMINED_DECLARATION_STATE
        run.failure.getMessage().contains("is a static local")
        run.failure.getMessage().contains(fragment)

        where:
        kind                                | file                                  | function                     | name      | fragment
        "without an initializer"            | FIXTURES + "decl_static_unassigned.c" | "inspect_static_unassigned" | "cached"  | "read without any assignment"
        "with an explicit NULL initializer" | FIXTURES + "decl_static_null.c"       | "inspect_static_null"       | "preset"  | "initializer does not run on every call"
    }

    def "the same local name in different functions is matched with the declaration of its own function"() {
        given:
        def first = prepare(FIXTURES + "decl_scopes.c", "inspect_first_scope", 13, 11)
        def second = prepare(FIXTURES + "decl_scopes.c", "inspect_second_scope", 22, 11)

        expect:
        first.translated.document().operations().findAll { it instanceof PathOperation.Declare } ==
            [new PathOperation.Declare("current", new PointerValue.UnknownPtr())]
        second.translated.document().operations().findAll { it instanceof PathOperation.Declare } ==
            [new PathOperation.Declare("current", new PointerValue.UninitializedPtr())]
        storageOf(first, "current") == AUTOMATIC
        storageOf(second, "current") == AUTOMATIC
    }

    def "the local of #function is matched with the Clang declaration of its own line"() {
        given:
        def run = prepare(FIXTURES + "decl_match.c", function, line, column)

        expect:
        run.facts.status() == AVAILABLE
        def locals = run.slice.nodes().findAll { it.kind() == CpgNode.Kind.LOCAL }
        locals.size() == expected.size()
        locals.collect { storageOf(run, it) }.sort() == expected.sort()

        where:
        function                     | line | column | expected
        "inspect_static_first"       | 15   | 11     | [STATIC]
        "inspect_automatic_same_name" | 24  | 11     | [AUTOMATIC]
        "inspect_repeated_name"      | 32   | 11     | [AUTOMATIC, AUTOMATIC, AUTOMATIC]
        "inspect_nested_lines"       | 42   | 15     | [AUTOMATIC, AUTOMATIC]
        "inspect_same_line_shadow"   | 52   | 56     | [AUTOMATIC, AUTOMATIC]
        "inspect_utf8_columns"       | 62   | 11     | [AUTOMATIC, STATIC]
        "inspect_utf8_shadow_line"   | 70   | 110    | [AUTOMATIC, STATIC]
    }

    def "a pointer read without an assignment on the path keeps the Clang facts and stays undetermined when #kind"() {
        given:
        def run = prepare(file, function, line, 11)

        expect:
        run.facts.status() == AVAILABLE
        def local = run.slice.nodes().find { it.kind() == CpgNode.Kind.LOCAL }
        run.path.declarations()[local.definitions().first().id()] ==
                new ExtractedCpgPath.Declaration(local.location(), false, ExtractedCpgPath.Declaration.Storage.AUTOMATIC, true)
        run.path.elements()*.kind() == kinds
        !run.path.elements().any { it.definitions()*.name().contains("current") }
        run.translated == null
        run.failure.reason() == UnsupportedCpgTranslationException.Reason.UNDETERMINED_DECLARATION_STATE
        run.failure.getMessage().contains(fragment)

        where:
        kind                               | file                                | function                 | line | kinds                                                                                        | fragment
        "its address is passed to a callee" | FIXTURES + "decl_pointer_write.c"   | "inspect_pointer_write"  | 18   | [CpgPathElement.Kind.CONTROL_PREDICATE, CpgPathElement.Kind.CALL, CpgPathElement.Kind.TARGET] | "pointer 'current' is read without any assignment on the path and its address is taken in the function"
    }

    def "a pointer without initializer whose address is never taken is declared uninitialized at its use and the mapper reports the violation at the target"() {
        given:
        def run = prepare(FIXTURES + "decl_used_uninitialized.c", "inspect_used_uninitialized", 14, 11)

        expect:
        run.facts.status() == AVAILABLE
        def local = run.slice.nodes().find { it.kind() == CpgNode.Kind.LOCAL }
        run.path.declarations()[local.definitions().first().id()] ==
                new ExtractedCpgPath.Declaration(local.location(), false, ExtractedCpgPath.Declaration.Storage.AUTOMATIC, false)
        run.path.elements()*.kind() == [CpgPathElement.Kind.CONTROL_PREDICATE, CpgPathElement.Kind.TARGET]
        run.failure == null
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", new PointerValue.UninitializedPtr()),
            new PathOperation.Deref("current.value")
        ]
        run.translated.provenance()*.phase() == [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION]
        run.translated.provenance()[1].explanation().endsWith(", uninitialized at its declaration: automatic storage,"
                + " no initializer, no address-of operator for it in the translation unit")

        and: "the model names the violation, the witness contains only the input object, and the validation reproduces it"
        run.generation instanceof TestDataGenerationResult.Success
        def success = (TestDataGenerationResult.Success) run.generation
        success.mapping().status() == ResultStatus.VIOLATION
        success.mapping().violationKind() == ViolationKind.UNINITIALIZED_POINTER_USE
        success.mapping().terminalOperationIndex() == 2
        success.mapping().variables() == [head: new PointerValue.KnownPtr(1), current: new PointerValue.UninitializedPtr()]
        success.mapping().inputStructure().keySet() == [1] as Set
        success.testData().objects()*.id() == ["object_1"]
        success.testData().metadata().replayStatus() == ResultStatus.VIOLATION
        success.testData().metadata().replayViolationKind() == ViolationKind.UNINITIALIZED_POINTER_USE

        when: "without Clang the same target stays undetermined, because the storage class and the address fact are missing"
        withoutFacts(run)

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == UnsupportedCpgTranslationException.Reason.UNDETERMINED_DECLARATION_STATE
        error.message.contains("the slice does not show whether it is initialized")
    }

    def "a write through a pointer in a callee is a use of the variable on the path, not an assignment"() {
        given:
        def run = prepare(FIXTURES + "decl_pointer_write.c", "inspect_pointer_write", 18, 11)

        expect:
        def call = run.path.elements().find { it.kind() == CpgPathElement.Kind.CALL }
        call.uses()*.name() == ["current", "head"]
        call.definitions().isEmpty()
        call.call().name() == "set"
    }

    def "a pointer written through an address taken in #where is read without an assignment on the path and stays undetermined"() {
        given:
        def run = prepare(FIXTURES + file, function, line, 11)

        expect:
        run.facts.status() == AVAILABLE
        def local = run.slice.nodes().find {
            it.kind() == CpgNode.Kind.LOCAL && it.definitions()*.name().contains("current")
        }
        run.path.declarations()[local.definitions().first().id()] ==
                new ExtractedCpgPath.Declaration(local.location(), false,
                        ExtractedCpgPath.Declaration.Storage.AUTOMATIC, true)
        run.translated == null
        run.failure.reason() == UnsupportedCpgTranslationException.Reason.UNDETERMINED_DECLARATION_STATE
        run.failure.getMessage().contains("pointer 'current' is read without any assignment on the path")
        run.failure.getMessage().contains("its address is taken")

        where:
        where                                           | file                        | function                      | line
        "a declaration initializer"                     | "decl_pointer_write_init.c" | "inspect_pointer_write_init" | 19
        "__builtin_addressof, which has no & operator"  | "decl_builtin_address.c"    | "inspect_builtin_address"    | 18
    }

    def "an assignment whose source the exporter cannot structure refuses the target instead of leaving the pointer uninitialized"() {
        given:
        def source = Path.of(FIXTURES + "decl_assigned_by_call.c").toAbsolutePath()
        def session = frontend.openSession(source)

        when:
        def entries
        try (def open = session) {
            def target = new TargetPoint("inspect_assigned_by_call", new SourceLocation(source.toString(), 19, 11))
            entries = new SourceTargetBatchOrchestrator(open::declarationFacts)
                    .process(open.analyzeAll([target])).entries()
        }

        then:
        entries*.status() == [SourceTargetBatchResult.Status.UNSUPPORTED]
        entries*.reasonCode() == ["UNSUPPORTED_RELEVANT_CONSTRUCT"]
        entries*.lastSuccessfulStage() == [SourceTargetBatchResult.Stage.STRUCTURE_EXTRACTION]
        !entries.first().diagnostic().contains("uninitialized")
    }

    def "a local name shadowed on the path is still rejected before any declaration is translated"() {
        given:
        def run = prepare(FIXTURES + "decl_scopes.c", function, line, column)

        expect:
        run.translated == null
        run.failure.reason() == UnsupportedCpgTranslationException.Reason.UNRESOLVED_ALIAS

        where:
        function                    | line | column
        "inspect_nested_scope"      | 32   | 15
        "inspect_same_line_shadow"  | 42   | 56
    }

    def "Clang is run once per source for all targets of a session and the facts are reused"() {
        given:
        def counting = new CountingReader(new ClangDeclarations("/usr/bin/clang", LIMIT, 64L << 20))
        def source = Path.of(FIXTURES + "decl_static.c").toAbsolutePath()
        def local = frontend(counting).openSession(source)

        when:
        def entries
        def facts
        try (def open = local) {
            def targets = open.discover().candidates()*.target()
            assert targets.size() == 2
            entries = new SourceTargetBatchOrchestrator(open::declarationFacts)
                    .process(open.analyzeAll(targets)).entries()
            facts = open.declarationFacts(source)
            assert open.declarationFacts(source).is(facts)
        }

        then:
        entries*.status() == [SourceTargetBatchResult.Status.GENERATED] * 2
        counting.calls == [(source): 1]
        facts.status() == AVAILABLE
    }

    def "a source that changed after the CPG was built has no declaration facts"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-declaration-stale-")
        def source = directory.resolve("stale.c")
        Files.copy(Path.of(FIXTURES + "decl_static.c"), source)
        def local = frontend(new ClangDeclarations("/usr/bin/clang", LIMIT, 64L << 20)).openSession(source.toAbsolutePath())

        when:
        Files.writeString(source, Files.readString(source) + "/* changed */\n")
        local.declarationFacts(source.toAbsolutePath())

        then:
        def error = thrown(IOException)
        error.getMessage().contains("source files changed")

        cleanup:
        local?.close()
        directory?.toFile()?.deleteDir()
    }

    def "a C++ source does not use the declaration reader"() {
        given:
        def counting = new CountingReader(new ClangDeclarations("/usr/bin/clang", LIMIT, 64L << 20))
        def source = Path.of("src/test/resources/frontend/cpp_nullptr.cpp").toAbsolutePath()

        when:
        def facts
        try (def open = frontend(counting).openSession(source)) {
            facts = open.declarationFacts(source)
        }

        then:
        facts.is(DeclarationFacts.NONE)
        counting.calls.isEmpty()
    }

    private static JoernSourceFrontend frontend(DeclarationReader declarationReader) {
        def joern = Path.of(System.getProperty("heapmapper.joern.cli"))
        new JoernSourceFrontend(joern.resolve("joern-parse"), joern.resolve("joern"),
                Duration.ofMinutes(5), new ClangCxx17EligibilityValidator(), declarationReader)
    }

    private Map prepare(String file, String function, int line, int column) {
        def source = Path.of(file).toAbsolutePath()
        def session = sessions.computeIfAbsent(source) { frontend.openSession(it) }
        def target = new TargetPoint(function, new SourceLocation(source.toString(), line, column))
        def result = session.analyze(source, target)
        assert result instanceof SourceAnalysisResult.Success: result
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def facts = session.declarationFacts(source)
        def path = new CpgPathExtractor().extract(slice, target, facts)
        def run = [source: source, slice: slice, facts: facts, path: path, target: target,
                   translated: null, failure: null, generation: null]
        try {
            run.translated = new CpgToPathTranslator().translate(path,
                    new CpgStructureExtractor().extract(slice),
                    new EntryPointerSymbolResolver().resolve(slice, path).symbolId())
            run.generation = new GeneratedTestDataGenerator().generate((ExtractedPath) run.translated)
        } catch (UnsupportedCpgTranslationException error) {
            run.failure = error
        }
        run
    }

    private TestDataGenerationResult withoutFacts(Map run) {
        def path = new CpgPathExtractor().extract((CpgSlice) run.slice, (TargetPoint) run.target)
        def translated = new CpgToPathTranslator().translate(path,
                new CpgStructureExtractor().extract((CpgSlice) run.slice),
                new EntryPointerSymbolResolver().resolve((CpgSlice) run.slice, path).symbolId())
        new GeneratedTestDataGenerator().generate(translated)
    }

    private static ExtractedCpgPath.Declaration.Storage storageOf(Map run, String name) {
        def local = run.slice.nodes().find {
            it.kind() == CpgNode.Kind.LOCAL && it.definitions()*.name().contains(name)
        }
        storageOf(run, local)
    }

    private static ExtractedCpgPath.Declaration.Storage storageOf(Map run, CpgNode local) {
        run.path.declarations()[local.definitions().first().id()].storage()
    }

    private static class CountingReader implements DeclarationReader {
        final DeclarationReader delegate
        final Map<Path, Integer> calls = [:]

        CountingReader(DeclarationReader delegate) {
            this.delegate = delegate
        }

        DeclarationFacts read(Path source) {
            calls[source] = (calls[source] ?: 0) + 1
            delegate.read(source)
        }
    }
}
