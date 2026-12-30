package heapmapper.frontend

import com.fasterxml.jackson.databind.ObjectMapper
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.execution.ExecutableStage
import heapmapper.execution.ExecutableTestConfiguration
import heapmapper.execution.ExecutableTestRequest
import heapmapper.execution.ExecutableTestResult
import heapmapper.generator.GeneratedTestData
import heapmapper.model.LifetimeState
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.reachability.ReachabilityChange
import heapmapper.reachability.ReachabilityChangeAnalyzer
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT
import static heapmapper.pipeline.SourceTargetBatchResult.Status.GENERATED
import static heapmapper.reachability.ReachabilityChange.Roots.ENTRY_ROOT
import static heapmapper.reachability.ReachabilityChange.Roots.FUNCTION_STATE
import static heapmapper.reachability.ReachabilityChange.Status.CONCLUSIVE

@Requires({ System.getProperty("heapmapper.joern.cli") != null &&
    Files.isExecutable(Path.of("/usr/bin/clang")) })
class ReachabilityChangeSourceSpec extends Specification {

    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)
    private static final def AT_3 = new PointerValue.KnownPtr(3)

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

    def "a detached list element is lost for the entry pointer root and kept by the function's own reference"() {
        given:
        def run = prepare("reachability-changes/detach.c", "detach", 15, 11)

        expect:
        run.status == GENERATED
        run.mapping.status() == ResultStatus.SAFE
        run.translated.document().operations() == [
                new PathOperation.Constraint("head != NULL"),
                new PathOperation.Declare("second", new PointerValue.UnknownPtr()),
                new PathOperation.Assign("second", "head.next"),
                new PathOperation.Constraint("second != NULL"),
                new PathOperation.Declare("third", new PointerValue.UnknownPtr()),
                new PathOperation.Assign("third", "second.next"),
                new PathOperation.Constraint("third != NULL"),
                new PathOperation.Assign("second.next", "NULL"),
                new PathOperation.Deref("third.value")]

        and:
        run.mapping.objects().keySet() == [1, 2, 3] as Set
        run.mapping.inputStructure().get(1).pointerFields() == [next: AT_2]
        run.mapping.inputStructure().get(2).pointerFields() == [next: AT_3]
        run.mapping.inputStructure().get(3).pointerFields().isEmpty()
        run.mapping.object(2).pointerFields() == [next: new PointerValue.NullPtr()]
        run.mapping.object(3).lifetime() == LifetimeState.LIVE
        run.mapping.entryPointer() == AT_1
        run.mapping.variables() == [head: AT_1, second: AT_2, third: AT_3]

        and:
        def data = run.data
        data.objects()*.id() == ["object_1", "object_2", "object_3"]
        data.objects()[0].pointerFields()["next"] == new GeneratedTestData.ObjectReference("object_2", BACKEND_WITNESS)
        data.objects()[1].pointerFields()["next"] == new GeneratedTestData.ObjectReference("object_3", BACKEND_WITNESS)
        data.objects()[2].pointerFields()["next"] == new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(run.mapping, ENTRY_ROOT)
        def state = ReachabilityChangeAnalyzer.analyse(run.mapping, FUNCTION_STATE)

        then:
        caller.status() == CONCLUSIVE
        caller.rootsBefore() == [1] as Set
        caller.rootsAtTarget() == [1] as Set
        caller.before().reachable() == [1, 2, 3] as Set
        caller.atTarget().reachable() == [1, 2] as Set
        caller.addresses(caller.stayedReachable()) == [1, 2]
        caller.addresses(caller.becameUnreachable()) == [3]
        caller.atTarget().unreachable() == [3] as Set
        caller.endedByDeallocation().isEmpty()
        caller.createdOnPath().isEmpty()

        and:
        state.status() == CONCLUSIVE
        state.rootsAtTarget() == [1, 2, 3] as Set
        state.addresses(state.stayedReachable()) == [1, 2, 3]
        state.becameUnreachable().isEmpty()
    }

    def "the generated input of the detached list is reproduced by the executable stage"() {
        given:
        def run = prepare("reachability-changes/detach.c", "detach", 15, 11)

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

    def "a freed input object is reported as ended by deallocation, not as lost"() {
        given:
        def run = prepare("allocation-families/free_head.c", "release", 10, 5)

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(run.mapping, ENTRY_ROOT)

        then:
        run.status == GENERATED
        caller.status() == CONCLUSIVE
        caller.addresses(caller.endedByDeallocation()) == [1]
        caller.becameUnreachable().isEmpty()
        caller.atTarget().referencedExpired() == [1] as Set
    }

    def "the report of analyze-source carries the reachability at the target point as an optional field"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-reachability-")
        def source = Path.of("src/test/resources/frontend/reachability-changes/detach.c").toAbsolutePath()
        def stdout = Files.createTempFile(directory, "stdout-", ".json")
        def stderr = Files.createTempFile(directory, "stderr-", ".txt")
        def command = [Path.of(System.getProperty("java.home"), "bin/java"),
                       "-Djdk.lang.Process.launchMechanism=VFORK", "-Djava.io.tmpdir=$directory", '-cp',
                       System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                       'heapmapper.Main', 'analyze-source', source, '--joern-cli',
                       System.getProperty("heapmapper.joern.cli")]

        when:
        def builder = new ProcessBuilder(command.collect { it.toString() })
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        def process = builder.start()
        def finished = process.waitFor(5, TimeUnit.MINUTES)

        then:
        finished
        Files.size(stderr) == 0
        def report = new ObjectMapper().readTree(stdout.toFile())
        def target = report.targets.find { it.target_id.asText() == "detach@15:11" }
        report.targets.size() == 3
        report.targets.every { it.has("reachability_at_target") }
        target.preparation.status.asText() == "GENERATED"
        target.preparation.structure_size.objects.asInt() == 3
        def reachability = target.reachability_at_target
        reachability.point.asText() == "TARGET_OPERATION"
        reachability.basis.asText().startsWith("MAPPER_STATE_PARTIALLY_DEFINED")
        reachability.moment.asText().startsWith("state after the target operation")
        reachability.entry_root.status.asText() == "CONCLUSIVE"
        reachability.entry_root.roots_at_target*.asInt() == [1]
        reachability.entry_root.reachable_before*.asInt() == [1, 2, 3]
        reachability.entry_root.reachable_at_target*.asInt() == [1, 2]
        reachability.entry_root.stayed_reachable*.asInt() == [1, 2]
        reachability.entry_root.became_unreachable*.asInt() == [3]
        reachability.entry_root.ended_by_deallocation.size() == 0
        reachability.function_state.status.asText() == "CONCLUSIVE"
        reachability.function_state.roots_at_target*.asInt() == [1, 2, 3]
        reachability.function_state.became_unreachable.size() == 0
        !target.preparation.has("reachability")
        target.target_id.asText() == "detach@15:11"

        cleanup:
        if (directory != null) {
            Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    private Map prepare(String fixture, String function, int line, int column) {
        def source = Path.of("src/test/resources/frontend", fixture).toAbsolutePath()
        def session = sessions.computeIfAbsent(source) { frontend.openSession(source) }
        def point = new TargetPoint(function, new SourceLocation(source.toString(), line, column))
        def entry = new SourceTargetBatchOrchestrator(session::declarationFacts)
                .process(session.analyzeAll([point])).entries().getFirst()
        def artifacts = entry.artifacts()
        [source: source, status: entry.status(), reason: entry.reasonCode(), slice: artifacts?.slice(),
         translated: artifacts?.translatedPath(), mapping: artifacts?.mappingResult(),
         data: artifacts?.generatedTestData()]
    }
}
