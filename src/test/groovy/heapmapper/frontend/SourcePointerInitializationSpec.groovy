package heapmapper.frontend

import heapmapper.cpg.CpgNode
import heapmapper.cpg.CpgSlice
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.CpgPathElement
import heapmapper.extractor.UnsupportedCpgTranslationException
import heapmapper.extractor.CpgPathExtractor
import heapmapper.extractor.CpgToPathTranslator
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.extractor.EntryPointerSymbolResolver
import heapmapper.extractor.ExtractedCpgPath
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationProvenance
import heapmapper.pipeline.SourceTargetBatchResult
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import spock.lang.Requires
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.UnsupportedCpgTranslationException.Reason
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION

@Requires({ System.getProperty("heapmapper.joern.cli") != null })
class SourcePointerInitializationSpec extends Specification {

    private static final def NULL = new PointerValue.NullPtr()
    private static final def UNKNOWN = new PointerValue.UnknownPtr()
    private static final def UNINITIALIZED = new PointerValue.UninitializedPtr()
    private static final String FIXTURES = "src/test/resources/frontend/pointer-initialization/"

    def "a declaration without an initializer is translated as uninitialized before its own assignment"() {
        given:
        def run = analyze("examples/source/local_uninitialized.c", "inspect_local_uninitialized", 15, 11)
        def symbol = run.path.elements()[1].definitions().first()

        expect:
        run.path.declarations() == [(symbol.id()):
                new ExtractedCpgPath.Declaration(new SourceLocation(run.source.toString(), 13, 10), false)]
        run.path.elements()[1].definitions().first().location() ==
            new SourceLocation(run.source.toString(), 14, 5)
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", UNINITIALIZED),
            new PathOperation.Assign("current", "head.next"),
            new PathOperation.Deref("current.value")
        ]
        declaration(run).cpgNodeIds() == [symbol.declarationId(), run.path.elements()[1].nodeId()]
        declaration(run).explanation() ==
            "declaration of local pointer 'current' before ${run.path.elements()[1].nodeId()}"
        generated(run, [current: 2], 2)
    }

    def "a declaration with an explicit NULL starts NULL"() {
        given:
        def run = analyze("decl_null_init.c", "inspect_null_init", 18, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", NULL),
            new PathOperation.Assign("current", "NULL"),
            new PathOperation.Assign("current", "head"),
            new PathOperation.Constraint("current != NULL"),
            new PathOperation.Deref("current.value")
        ]
        run.translated.provenance()*.phase() == [
            INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION,
            RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION
        ]
        declaration(run).explanation().endsWith(", initialized with NULL by it")
        generated(run, [current: 1], 1)
    }

    def "integer zero as the null pointer constant starts NULL"() {
        given:
        def run = analyze("examples/source/local_zero.c", "inspect_local_zero", 19, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", NULL),
            new PathOperation.Assign("current", "NULL"),
            new PathOperation.Assign("current", "head.next"),
            new PathOperation.Constraint("current != NULL"),
            new PathOperation.Deref("current.value")
        ]
        declaration(run).explanation().endsWith(", initialized with NULL by it")
        generated(run, [current: 2], 2)
    }

    def "declarations initialized from the parameter and from another local keep their values and the alias"() {
        given:
        def run = analyze("decl_parameter_init.c", "inspect_parameter_init", 15, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("alias", UNKNOWN),
            new PathOperation.Assign("alias", "head"),
            new PathOperation.Declare("copy", UNKNOWN),
            new PathOperation.Assign("copy", "alias"),
            new PathOperation.Deref("copy.value")
        ]
        run.path.declarations().size() == 2
        run.path.declarations().values()*.location()*.line().toSet() == [13, 14] as Set
        run.path.declarations().values()*.initialized() == [true, true]
        declaration(run).explanation().endsWith(", initialized by it")
        generated(run, [head: 1, alias: 1, copy: 1], 1)
    }

    def "a declaration initialized from a pointer field and then reassigned keeps the last value"() {
        given:
        def run = analyze("examples/source/local_reassign.c", "inspect_local_reassign", 15, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", UNKNOWN),
            new PathOperation.Assign("current", "head.next"),
            new PathOperation.Assign("current", "head"),
            new PathOperation.Deref("current.value")
        ]
        generated(run, [current: 1], 2)
    }

    def "an unused local pointer never reaches the internal representation"() {
        given:
        def run = analyze("decl_unused.c", "inspect_unused_local", 18, 11)

        expect:
        run.slice.nodes().findAll { it.kind() == CpgNode.Kind.LOCAL }*.code() == ["Cell *current"]
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", UNKNOWN),
            new PathOperation.Assign("current", "head.next"),
            new PathOperation.Constraint("current != NULL"),
            new PathOperation.Deref("current.value")
        ]
        generated(run, [current: 2], 2)
    }

    def "a sequence of assignments NULL, object, object keeps the last value"() {
        given:
        def run = analyze("decl_sequence.c", "inspect_sequence", 19, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("current", NULL),
            new PathOperation.Assign("current", "NULL"),
            new PathOperation.Assign("current", "head.next"),
            new PathOperation.Constraint("current != NULL"),
            new PathOperation.Assign("current", "head"),
            new PathOperation.Deref("current.value")
        ]
        generated(run, [current: 1], 2)
    }

    def "two declarations on one line are told apart by the position of each declared name"() {
        given:
        def run = analyze("decl_two_on_line.c", "inspect_two_on_line", 17, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("first", UNKNOWN),
            new PathOperation.Assign("first", "head"),
            new PathOperation.Declare("second", UNKNOWN),
            new PathOperation.Assign("second", "first.next"),
            new PathOperation.Constraint("second != NULL"),
            new PathOperation.Deref("second.value")
        ]
        run.path.declarations().values()*.location()*.line().toSet() == [13] as Set
        run.path.declarations().values()*.initialized() == [true, true]
        generated(run, [first: 1, second: 2], 2)
    }

    def "without Clang a static local pointer assigned before its first read is generated like an automatic one"() {
        given:
        def run = analyze("decl_static.c", "inspect_static_local", 18, 11)

        expect:
        run.slice.nodes().findAll { it.kind() == CpgNode.Kind.LOCAL }*.code() == ["static Cell *cached"]
        run.path.declarations().values()*.location()*.line() == [9]
        run.path.declarations().values()*.initialized() == [false]
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("cached", UNINITIALIZED),
            new PathOperation.Assign("cached", "head.next"),
            new PathOperation.Constraint("cached != NULL"),
            new PathOperation.Deref("cached.value")
        ]
        generated(run, [cached: 2], 2)
    }

    def "without Clang a #storage local pointer initialized with NULL and read before any assignment is undetermined, never a first-call NULL"() {
        given:
        def source = source(file)
        def frontend = joernOnlyFrontend()
        def target = new TargetPoint(function, new SourceLocation(source.toString(), 14, 15))

        when:
        def run
        def failure
        try (def session = frontend.openSession(source)) {
            run = prepare(session, source, target)
            try {
                translate(run)
            } catch (UnsupportedCpgTranslationException error) {
                failure = error
            }
        }

        then:
        run.path.declarations().values()*.initialized() == [true]
        failure.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        failure.getMessage().contains("initialized with NULL at its declaration and read before any assignment")
        failure.getMessage().contains("static storage")

        where:
        storage     | file                      | function
        "static"    | "decl_static_null.c"      | "inspect_static_null"
        "automatic" | "decl_auto_null_read.c"   | "inspect_auto_null_read"
    }

    def "a conditionally initialized pointer has two control-flow paths to the target and stays unsupported"() {
        given:
        def source = source("decl_conditional.c")
        def frontend = joernOnlyFrontend()

        when:
        def entries
        try (def session = frontend.openSession(source)) {
            def targets = session.discover().candidates()*.target()
            entries = new SourceTargetBatchOrchestrator().process(session.analyzeAll(targets)).entries()
        }

        then:
        entries.findAll { it.target().location().line() == 15 }*.status() ==
            [SourceTargetBatchResult.Status.GENERATED]
        entries.findAll { it.target().location().line() == 20 }*.status() ==
            [SourceTargetBatchResult.Status.UNSUPPORTED]
        entries.findAll { it.target().location().line() == 20 }*.reasonCode() == ["AMBIGUOUS_CFG_PATH"]
    }

    def "a local pointer read without any assignment on the path is undetermined, never assumed uninitialized or NULL"() {
        given:
        def source = source("decl_used_uninitialized.c")
        def frontend = joernOnlyFrontend()

        when:
        def entries
        try (def session = frontend.openSession(source)) {
            def targets = session.discover().candidates()*.target()
            entries = new SourceTargetBatchOrchestrator().process(session.analyzeAll(targets)).entries()
        }

        then:
        entries*.target()*.location()*.line() == [14, 15]
        def used = entries.find { it.target().location().line() == 14 }
        used.status() == SourceTargetBatchResult.Status.UNSUPPORTED
        used.reasonCode() == "UNDETERMINED_DECLARATION_STATE"
        used.diagnostic().contains("is read without any assignment on the path")
        used.artifacts().translatedPath() == null
    }

    def "the declared state of a local pointer does not depend on the formatting of its declaration"() {
        given:
        def source = source("decl_formats.c")
        def frontend = joernOnlyFrontend()

        when:
        def states = [:]
        def session = frontend.openSession(source)
        try {
            fixtures.each { function, target ->
                def point = new TargetPoint(function, new SourceLocation(source.toString(), target[0], target[1]))
                states[function] = declaredStates(analyze(session, source, point).translated)
            }
        } finally {
            session.close()
        }

        then:
        states == fixtures.collectEntries { function, target -> [(function): target[2]] }

        where:
        fixtures = [
            fmt_same_line                  : [10, 11, [second: "UNKNOWN"]],
            fmt_multiline_pointer_first    : [16, 11, [second: "UNKNOWN"]],
            fmt_multiline_initializer_below: [22, 11, [second: "UNKNOWN"]],
            fmt_assign_on_next_line        : [28, 11, [second: "UNINITIALIZED"]],
            fmt_assign_on_same_line        : [33, 11, [second: "UNINITIALIZED"]],
            fmt_several_declarators        : [39, 11, [first: "UNKNOWN", second: "UNKNOWN", third: "UNINITIALIZED"]],
            fmt_extra_spaces               : [44, 11, [second: "UNKNOWN"]],
            fmt_comments_inside            : [49, 11, [second: "UNKNOWN"]]
        ]
    }

    def "a path that depends on a second pointer parameter is rejected before any declaration is translated"() {
        given:
        def source = source("decl_two_parameters.c")
        def frontend = joernOnlyFrontend()

        when:
        def entries
        try (def session = frontend.openSession(source)) {
            def targets = session.discover().candidates()*.target()
            entries = new SourceTargetBatchOrchestrator().process(session.analyzeAll(targets)).entries()
        }

        then:
        def dependent = entries.find { it.target().location().line() == 10 }
        dependent.status() == SourceTargetBatchResult.Status.UNSUPPORTED
        dependent.reasonCode() == "MULTIPLE_ENTRY_POINTER_ORIGINS"
        dependent.lastSuccessfulStage() == SourceTargetBatchResult.Stage.PATH_EXTRACTION
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null &&
        Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "a C++ target with a static local pointer is rejected by the Clang eligibility gate"() {
        given:
        def source = source("static_local.cpp")
        def frontend = joernOnlyFrontend()

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source,
                new TargetPoint("inspect_cpp_static_local", new SourceLocation(source.toString(), 9, 19))))

        then:
        result instanceof SourceAnalysisResult.Unsupported
        ((SourceAnalysisResult.Unsupported) result).reasonCode() == "STATIC_LOCAL_UNSUPPORTED"
        ((SourceAnalysisResult.Unsupported) result).reason().contains("static local 'saved'")
    }

    private static Map<String, String> declaredStates(ExtractedPath translated) {
        translated.document().operations().findAll { it instanceof PathOperation.Declare }.collectEntries {
            def declaration = (PathOperation.Declare) it
            [(declaration.var()): state(declaration.initial())]
        }
    }

    private static String state(PointerValue value) {
        value instanceof PointerValue.NullPtr ? "NULL"
                : value instanceof PointerValue.UnknownPtr ? "UNKNOWN" : "UNINITIALIZED"
    }

    private static JoernSourceFrontend joernOnlyFrontend() {
        def joern = Path.of(System.getProperty("heapmapper.joern.cli"))
        new JoernSourceFrontend(joern.resolve("joern-parse"), joern.resolve("joern"),
                Duration.ofMinutes(5), new ClangCxx17EligibilityValidator(),
                new ClangDeclarations("/nonexistent/clang", Duration.ofSeconds(30), 64L << 20))
    }

    private Map<String, Object> analyze(String file, String function, int line, int column) {
        def source = source(file)
        def frontend = joernOnlyFrontend()
        try (def session = frontend.openSession(source)) {
            return analyze(session, source,
                    new TargetPoint(function, new SourceLocation(source.toString(), line, column)))
        }
    }

    private Map<String, Object> analyze(JoernSourceSession session, Path source, TargetPoint target) {
        def run = prepare(session, source, target)
        run.translated = translate(run)
        run.generation = new GeneratedTestDataGenerator().generate((ExtractedPath) run.translated)
        run
    }

    private Map<String, Object> prepare(JoernSourceSession session, Path source, TargetPoint target) {
        def result = session.analyze(source, target)
        assert result instanceof SourceAnalysisResult.Success: result
        def slice = ((SourceAnalysisResult.Success) result).slice()
        [source: source, slice: slice, path: new CpgPathExtractor().extract(slice, target)]
    }

    private static ExtractedPath translate(Map<String, Object> run) {
        def slice = (CpgSlice) run.slice
        def path = (ExtractedCpgPath) run.path
        new CpgToPathTranslator().translate(path, new CpgStructureExtractor().extract(slice),
                new EntryPointerSymbolResolver().resolve(slice, path).symbolId())
    }

    private static Path source(String file) {
        Path.of(file.startsWith("examples/") ? file : FIXTURES + file).toAbsolutePath()
    }

    private static OperationProvenance declaration(Map<String, Object> run) {
        run.translated.provenance().find { it.cpgNodeIds().size() == 2 }
    }

    private static boolean generated(Map<String, Object> run, Map<String, Integer> variables, int objects) {
        def generation = run.generation
        assert generation instanceof TestDataGenerationResult.Success: generation
        def success = (TestDataGenerationResult.Success) generation
        assert success.mapping().status() == ResultStatus.SAFE
        variables.each { name, address ->
            assert success.mapping().variables()[name] == new PointerValue.KnownPtr(address):
                    success.mapping().variables()
        }
        assert success.testData().objects().size() == objects
        true
    }
}
