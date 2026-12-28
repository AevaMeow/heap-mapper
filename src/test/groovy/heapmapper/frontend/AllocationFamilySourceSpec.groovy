package heapmapper.frontend

import heapmapper.cpg.CpgNode
import heapmapper.execution.ExecutableStage
import heapmapper.execution.ExecutableTestConfiguration
import heapmapper.execution.ExecutableTestRequest
import heapmapper.execution.ExecutableTestResult
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.model.AllocationFamily
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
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

import static heapmapper.pipeline.SourceTargetBatchResult.Status.GENERATED
import static heapmapper.pipeline.SourceTargetBatchResult.Status.UNSUPPORTED

@Requires({ System.getProperty("heapmapper.joern.cli") != null &&
    Files.isExecutable(Path.of("/usr/bin/clang")) })
class AllocationFamilySourceSpec extends Specification {

    private static final def AT_1 = new PointerValue.KnownPtr(1)

    @Shared
    JoernSourceFrontend frontend

    @Shared
    Map<Path, JoernSourceSession> sessions = [:]

    def setupSpec() {
        frontend = new JoernSourceFrontend(Path.of(System.getProperty("heapmapper.joern.cli")))
    }

    def cleanupSpec() {
        sessions.values().each { it.close() }
    }

    def "the source language chooses the family that the harness uses for input objects"() {
        expect:
        SourceLanguage.C.inputAllocationFamily() == AllocationFamily.MALLOC
        SourceLanguage.CXX17.inputAllocationFamily() == AllocationFamily.NEW_SCALAR
    }

    def "a C free target: the input object is a MALLOC object of the harness whose lifetime ends by the free"() {
        given:
        def run = prepare("free_head.c", "release", 10, 5)

        expect:
        run.status == GENERATED
        run.translated.document().operations() == [
                new PathOperation.Constraint("head != NULL"),
                new PathOperation.Free("head")]
        run.mapping.object(1).origin() == heapmapper.model.MemoryOrigin.HEAP
        run.mapping.object(1).allocationFamily() == AllocationFamily.MALLOC
        run.mapping.object(1).input()
        run.mapping.object(1).lifetime() == LifetimeState.EXPIRED
        run.mapping.object(1).endReason() == LifetimeEndReason.DEALLOCATED
        run.mapping.inputStructure().get(1).allocationFamily() == AllocationFamily.MALLOC
        run.mapping.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        run.mapping.inputStructure().get(1).endReason() == null
        run.mapping.variables() == [head: AT_1]
        run.data.objects()*.id() == ["object_1"]
    }

    def "the harness materializes the C input with malloc and the function releases it without an error"() {
        given:
        def run = prepare("free_head.c", "release", 10, 5)

        when:
        def result = new ExecutableStage(new ExecutableTestConfiguration(
                "/usr/bin/clang", Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(5), 4 * 1024 * 1024, 512L * 1024 * 1024))
                .execute(new ExecutableTestRequest(run.source, run.slice, run.data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.markerReached()
        result.expectedDiagnosticMatched()
    }

    def "a C++17 target: input objects carry the NEW_SCALAR family that the C++ harness uses"() {
        given:
        def run = prepare("cpp_nullptr.cpp", "inspect_cpp_nullptr", 10, 11)

        expect:
        run.status == GENERATED
        run.language == SourceLanguage.CXX17
        run.mapping.object(1).allocationFamily() == AllocationFamily.NEW_SCALAR
        run.mapping.inputStructure().get(1).allocationFamily() == AllocationFamily.NEW_SCALAR
        run.mapping.object(1).lifetime() == LifetimeState.LIVE

        and:
        def explicit = new GeneratedTestDataGenerator().generate(run.translated, AllocationFamily.MALLOC)
        ((TestDataGenerationResult.Success) explicit).mapping().object(1).allocationFamily() ==
                AllocationFamily.MALLOC
    }

    def "the C++ harness materializes the NEW_SCALAR input with new and reaches the target"() {
        given:
        def run = prepare("cpp_nullptr.cpp", "inspect_cpp_nullptr", 10, 11)

        when:
        def result = new ExecutableStage(new ExecutableTestConfiguration(
                "/usr/bin/clang", Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(5), 4 * 1024 * 1024, 512L * 1024 * 1024))
                .execute(new ExecutableTestRequest(run.source, run.slice, run.data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.markerReached()
        result.expectedDiagnosticMatched()
        run.mapping.object(1).allocationFamily() == AllocationFamily.NEW_SCALAR
    }

    def "an allocation call in the C source stays a typed refusal: the family is exported, the runtime object is not generated"() {
        given:
        def run = prepare("alloc_cell.c", "fill", 13, 11)

        expect:
        run.status == UNSUPPORTED
        run.reason == "UNSUPPORTED_MEMORY_OPERATION"
        def allocation = run.slice.nodes().find {
            it.call() != null && it.call().kind() == CpgNode.CallKind.MALLOC
        }
        allocation != null
        allocation.call().name() == "malloc"
        allocation.call().argumentSymbolIds().isEmpty()
    }

    private Map prepare(String fixture, String function, int line, int column) {
        def source = Path.of("src/test/resources/frontend", fixture.contains("cpp") ? "" : "allocation-families",
                fixture).toAbsolutePath()
        def session = sessions.computeIfAbsent(source) { frontend.openSession(source) }
        def point = new heapmapper.cpg.TargetPoint(function,
                new heapmapper.cpg.SourceLocation(source.toString(), line, column))
        def entry = new SourceTargetBatchOrchestrator(session::declarationFacts)
                .process(session.analyzeAll([point])).entries().getFirst()
        def artifacts = entry.artifacts()
        [source: source, language: session.language(), status: entry.status(), reason: entry.reasonCode(),
         slice: artifacts?.slice(), translated: artifacts?.translatedPath(),
         mapping: artifacts?.mappingResult(), data: artifacts?.generatedTestData()]
    }
}
