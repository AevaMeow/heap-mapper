package heapmapper.frontend

import heapmapper.cpg.DeclarationFacts
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.execution.ExecutableStage
import heapmapper.execution.ExecutableTestConfiguration
import heapmapper.execution.ExecutableTestRequest
import heapmapper.execution.ExecutableTestResult
import heapmapper.extractor.ExtractedPath
import heapmapper.generator.GeneratedTestData
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MappingResult
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT
import static heapmapper.pipeline.SourceTargetBatchResult.Status.GENERATED
import static heapmapper.pipeline.SourceTargetBatchResult.Status.UNSUPPORTED

@Requires({ System.getProperty("heapmapper.joern.cli") != null &&
    Files.isExecutable(Path.of("/usr/bin/clang")) })
class LocalObjectSourceSpec extends Specification {

    private static final String FIXTURES = "src/test/resources/frontend/local-objects/"
    private static final Duration LIMIT = Duration.ofSeconds(30)
    private static final Map TARGETS = [
            "local_single.c"  : ["process", 16, 11],
            "local_two.c"     : ["pair", 19, 11],
            "local_alias.c"   : ["alias", 17, 11],
            "local_nested.c"  : ["nested", 16, 11],
            "local_reassign.c": ["reassign", 16, 11],
            "local_modify.c"  : ["modify", 16, 11],
            "local_static.c"  : ["cached", 13, 11]]
    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)
    private static final def AT_3 = new PointerValue.KnownPtr(3)

    @Shared
    JoernSourceFrontend frontend

    @Shared
    JoernSourceFrontend frontendWithoutClang

    @Shared
    Map<List<Object>, JoernSourceSession> sessions = [:]

    def setupSpec() {
        frontend = frontend(new ClangDeclarations("/usr/bin/clang", LIMIT, 64L << 20))
        frontendWithoutClang = frontend(new ClangDeclarations("/nonexistent/clang", LIMIT, 64L << 20))
    }

    def cleanupSpec() {
        sessions.values().each { it.close() }
    }

    def "#fixture: a local object created by the function is generated without becoming an input object"() {
        given:
        def run = prepare(fixture, line)

        expect:
        run.status == GENERATED
        run.reason == null
        def operations = run.translated.document().operations()
        operations.findAll { it instanceof PathOperation.AddrOf }*.var() == locals
        operations.findAll { it instanceof PathOperation.AddrOf }*.origin() ==
                [MemoryOrigin.AUTOMATIC] * locals.size()
        operations.count { it instanceof PathOperation.EnterScope } == entries
        operations.count { it instanceof PathOperation.LeaveScope } == exits
        run.mapping.status() == ResultStatus.SAFE
        run.mapping.inputStructure().keySet() == [1] as Set
        run.mapping.object(1).origin() == MemoryOrigin.HEAP
        run.mapping.objects().size() == 1 + locals.size()
        run.mapping.objects().values().findAll { !it.input() }*.origin() ==
                [MemoryOrigin.AUTOMATIC] * locals.size()
        run.data.objects()*.id() == ["object_1"]
        run.data.root() == new GeneratedTestData.ObjectReference("object_1", BACKEND_WITNESS)
        run.data.metadata().witnessPseudoAddresses() == [object_1: 1]

        where:
        fixture            | line | locals             | entries | exits
        "local_single.c"   | 16   | ["local"]          | 0       | 0
        "local_two.c"      | 19   | ["first", "second"] | 0      | 0
        "local_alias.c"    | 17   | ["local"]          | 0       | 0
        "local_nested.c"   | 16   | ["local"]          | 1       | 1
        "local_reassign.c" | 16   | ["local"]          | 0       | 0
        "local_modify.c"   | 16   | ["local"]          | 0       | 0
    }

    def "the demo function: the local object refers to the input object and the input object is changed only at runtime"() {
        given:
        def run = prepare("local_single.c", 16)

        expect:
        run.translated.document().operations() == [
                new PathOperation.Constraint("head != NULL"),
                new PathOperation.AddrOf("local", MemoryOrigin.AUTOMATIC),
                new PathOperation.Assign("local.value", "42"),
                new PathOperation.Assign("local.next", "head"),
                new PathOperation.Declare("current", new PointerValue.UnknownPtr()),
                new PathOperation.Assign("current", "local"),
                new PathOperation.Declare("next", new PointerValue.UnknownPtr()),
                new PathOperation.Assign("next", "current.next"),
                new PathOperation.Assign("next.value", "10"),
                new PathOperation.Deref("next.value")]

        and:
        run.mapping.object(2).lifetime() == LifetimeState.LIVE
        run.mapping.object(2).scalarFields() == [value: 42]
        run.mapping.object(2).pointerFields() == [next: AT_1]
        run.mapping.object(1).scalarFields() == [value: 10]
        run.mapping.inputStructure().get(1).scalarFields().isEmpty()
        run.mapping.inputStructure().get(1).pointerFields().isEmpty()
        run.mapping.variables() == [head: AT_1, local: AT_2, current: AT_2, next: AT_1]

        and:
        run.data.objects()[0].scalarFields() == [value: new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)]
        run.data.objects()[0].pointerFields() == [next: new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)]
    }

    def "two local objects are independent instances with their own fields"() {
        given:
        def run = prepare("local_two.c", 19)

        expect:
        run.mapping.object(2) != run.mapping.object(3)
        run.mapping.object(2).scalarFields() == [value: 2]
        run.mapping.object(3).scalarFields() == [value: 2]
        run.mapping.object(2).pointerFields() == [next: AT_1]
        run.mapping.object(3).pointerFields() == [next: AT_1]
        run.mapping.variables() == [head: AT_1, first: AT_2, second: AT_3, a: AT_2, b: AT_3]
    }

    def "two pointers to one local object share one identity and one field state"() {
        given:
        def run = prepare("local_alias.c", 17)

        expect:
        run.mapping.objects().keySet() == [1, 2] as Set
        run.mapping.variables() == [head: AT_1, local: AT_2, first: AT_2, second: AT_2]
        run.mapping.object(2).scalarFields() == [value: 9]
    }

    def "a local object of a nested block ends its lifetime before the target and keeps its history"() {
        given:
        def run = prepare("local_nested.c", 16)

        expect:
        run.translated.document().operations() == [
                new PathOperation.Constraint("head != NULL"),
                new PathOperation.Declare("second", new PointerValue.NullPtr()),
                new PathOperation.Assign("second", "NULL"),
                new PathOperation.EnterScope(),
                new PathOperation.AddrOf("local", MemoryOrigin.AUTOMATIC),
                new PathOperation.Assign("local.next", "head"),
                new PathOperation.Assign("second", "local.next"),
                new PathOperation.LeaveScope(),
                new PathOperation.Deref("second.value")]

        and:
        run.mapping.object(2).lifetime() == LifetimeState.EXPIRED
        run.mapping.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        run.mapping.object(2).pointerFields() == [next: AT_1]
        run.mapping.variables() == [head: AT_1, second: AT_1]
        run.data.objects()*.id() == ["object_1"]
    }

    def "a reference is reassigned within the lifetime of the local object"() {
        given:
        def run = prepare("local_reassign.c", 16)

        expect:
        run.translated.document().operations().count {
            it instanceof PathOperation.Assign && it.lhs() == "current"
        } == 3
        run.mapping.variables() == [head: AT_1, local: AT_2, current: AT_2]
        run.mapping.object(2).scalarFields() == [value: 3]
    }

    def "fields of a local object are changed by the function and read back through a pointer"() {
        given:
        def run = prepare("local_modify.c", 16)

        expect:
        run.mapping.object(2).lifetime() == LifetimeState.LIVE
        run.mapping.object(2).scalarFields() == [value: 43]
        run.mapping.inputStructure().get(1).scalarFields().isEmpty()
    }

    def "a static local object is refused because its content at the call is unknown"() {
        given:
        def run = prepare("local_static.c", 13)

        expect:
        run.status == UNSUPPORTED
        run.reason == "LOCAL_OBJECT_UNSUPPORTED"
        run.diagnostic.contains("cache of STATIC storage")
        run.translated.document().operations().findAll { it instanceof PathOperation.AddrOf }*.origin() ==
                [MemoryOrigin.STATIC]
        run.mapping == null
    }

    def "without Clang the origin of a local object is unknown and generation is refused"() {
        given:
        def run = prepare("local_single.c", 16, frontendWithoutClang)

        expect:
        run.facts.status() == DeclarationFacts.Status.UNAVAILABLE
        run.status == UNSUPPORTED
        run.reason == "LOCAL_OBJECT_UNSUPPORTED"
        run.translated.document().operations().findAll { it instanceof PathOperation.AddrOf }*.origin() ==
                [MemoryOrigin.UNKNOWN]
    }

    def "the translated path has no scope operations without declaration facts"() {
        given:
        def run = prepare("local_nested.c", 16, frontendWithoutClang)

        expect:
        run.translated.document().operations().every { !(it instanceof PathOperation.EnterScope) }
        run.translated.document().operations().every { !(it instanceof PathOperation.LeaveScope) }
        run.translated.document().operations().findAll { it instanceof PathOperation.AddrOf }*.origin() ==
                [MemoryOrigin.UNKNOWN]
    }

    def "generation for the demo target is repeatable"() {
        when:
        def first = prepare("local_single.c", 16)
        def second = prepare("local_single.c", 16)

        then:
        first.data == second.data
        first.mapping.objects() == second.mapping.objects()
        first.mapping.inputStructure() == second.mapping.inputStructure()
        first.mapping.variables() == second.mapping.variables()
        first.translated == second.translated
    }

    def "the executable stage reaches the demo target with the generated input"() {
        given:
        def run = prepare("local_single.c", 16)
        def original = Files.readAllBytes(run.source)

        when:
        def result = new ExecutableStage(new ExecutableTestConfiguration(
                "/usr/bin/clang", Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(5), 4 * 1024 * 1024, 512L * 1024 * 1024))
                .execute(new ExecutableTestRequest(run.source, run.slice, run.data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.markerReached()
        result.expectedDiagnosticMatched()
        result.runtimeOutput().contains(ExecutableStage.MARKER)
        Files.readAllBytes(run.source) == original
    }

    private Map prepare(String fixture, int line, JoernSourceFrontend withFrontend = frontend) {
        def target = TARGETS[fixture]
        assert target[1] == line
        def source = Path.of(FIXTURES, fixture).toAbsolutePath()
        def session = sessions.computeIfAbsent([withFrontend, source]) { withFrontend.openSession(source) }
        def point = new TargetPoint(target[0], new SourceLocation(source.toString(), line, target[2] as int))
        def entry = new SourceTargetBatchOrchestrator(session::declarationFacts)
                .process(session.analyzeAll([point])).entries().getFirst()
        def artifacts = entry.artifacts()
        [source: source, status: entry.status(), reason: entry.reasonCode(), diagnostic: entry.diagnostic(),
         slice: artifacts?.slice(), translated: artifacts?.translatedPath(),
         mapping: artifacts?.mappingResult(), data: artifacts?.generatedTestData(),
         facts: session.declarationFacts(source)]
    }

    private static JoernSourceFrontend frontend(DeclarationReader declarationReader) {
        def joern = Path.of(System.getProperty("heapmapper.joern.cli"))
        new JoernSourceFrontend(joern.resolve("joern-parse"), joern.resolve("joern"),
                Duration.ofMinutes(5), new ClangCxx17EligibilityValidator(), declarationReader)
    }
}
