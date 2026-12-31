package heapmapper.frontend

import com.fasterxml.jackson.databind.ObjectMapper
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

import static heapmapper.execution.LeakCheckStatus.NOT_APPLICABLE
import static heapmapper.execution.LeakCheckStatus.NOT_REPORTED
import static heapmapper.execution.LeakCheckStatus.NOT_REQUESTED
import static heapmapper.execution.LeakCheckStatus.OWNERSHIP_UNSPECIFIED
import static heapmapper.execution.LeakCheckStatus.REPORTED

@Requires({ System.getProperty('heapmapper.joern.cli') != null &&
    Files.isExecutable(Path.of('/usr/bin/clang')) })
class LeakCheckCliSpec extends Specification {

    private static final String JOERN = System.getProperty('heapmapper.joern.cli')
    private static final String DETACH = 'src/test/resources/frontend/reachability-changes/detach.c'
    private static final String FREE_HEAD = 'src/test/resources/frontend/allocation-families/free_head.c'
    private static final String GUARDED_CHAIN = 'examples/source/guarded_chain.c'

    @Shared
    Path work

    def setupSpec() {
        work = Files.createTempDirectory('heap-mapper-leak-cli-')
    }

    def cleanupSpec() {
        if (work != null) {
            Files.walk(work).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    def "HARNESS_OWNED on detach.c: the input is generated, the target is reached and LeakSanitizer reports nothing"() {
        given:
        def out = Files.createDirectories(work.resolve('detach'))

        when:
        def run = cli(['analyze-source', DETACH, '--joern-cli', JOERN, '--execute',
                       '--check-leaks', '--input-ownership', 'HARNESS_OWNED', '--output-dir', out.toString()])
        def target = run.result.targets.find { it.target_id.asText() == 'detach@15:11' }
        def leak = target.leak_check

        then:
        run.code == 0
        run.stderr.contains('--input-ownership HARNESS_OWNED is a contract given by the user for the whole call')
        target.preparation.status.asText() == 'GENERATED'
        target.preparation.structure_size.objects.asInt() == 3
        target.execution.status.asText() == 'EXECUTED'
        target.execution.run.asText() == 'COMPLETED'
        target.execution.target_reach.asText() == 'REACHED'
        target.execution.sanitizer.asText() == 'NOT_REPORTED'
        target.execution.stage_outcome.asText() == 'TARGET_REACHED'
        target.execution.stage_exit_code.asInt() == 0
        leak.status.asText() == NOT_REPORTED.name()
        leak.requested.asBoolean()
        leak.applied.asBoolean()
        leak.detect_leaks.asText() == '1'
        leak.ownership.asText() == 'HARNESS_OWNED'
        leak.ownership_source.asText() == 'USER_CONTRACT'
        leak.contract_scope.asText() == 'WHOLE_CALL'
        leak.model_released_before_target.size() == 0
        leak.refusal_reason.isNull()
        leak.availability.status.asText() == 'AVAILABLE'
        leak.target_reached.asBoolean()
        leak.exit_code.asInt() == 0
        leak.timed_out.asBoolean() == false
        leak.output_limit_exceeded.asBoolean() == false
        leak.leaked_objects.isNull()
        leak.report_lines.size() == 0
        leak.diagnostic.asText().contains('not a proof that no leak exists')
        leak.runtime_log.asText() == 'leak-check-003.log'
        Files.readString(out.resolve('leak-check-003.log')).contains('HEAP_MAPPER_SOURCE_TARGET_REACHED')
        !Files.exists(out.resolve('leak-check-001.log'))
        target.reachability_at_target.entry_root.became_unreachable*.asInt() == [3]

        and: 'the other two targets are generated but not executable: the check is not applicable there and no run log is written'
        def unsupported = run.result.targets.find { it.target_id.asText() == 'detach@10:20' }.leak_check
        unsupported.status.asText() == NOT_APPLICABLE.name()
        unsupported.refusal_reason.asText() == 'EXECUTION_UNSUPPORTED'
        unsupported.applied.asBoolean() == false
        unsupported.runtime_log.isNull()
    }

    def "free_head.c with HARNESS_OWNED is not applicable because the modelled path releases the input object"() {
        given:
        def out = Files.createDirectories(work.resolve('free-head'))

        when:
        def run = cli(['analyze-source', FREE_HEAD, '--joern-cli', JOERN, '--execute',
                       '--check-leaks', '--input-ownership', 'HARNESS_OWNED', '--output-dir', out.toString()])
        def target = run.result.targets[0]

        then:
        run.code == 0
        target.execution.status.asText() == 'EXECUTED'
        target.execution.target_reach.asText() == 'REACHED'
        target.leak_check.status.asText() == NOT_APPLICABLE.name()
        !target.leak_check.applied.asBoolean()
        target.leak_check.detect_leaks.asText() == '0'
        target.leak_check.refusal_reason.asText() == 'PATH_RELEASES_INPUT'
        target.leak_check.model_released_before_target*.asText() == ['object_1']
        target.leak_check.ownership_source.asText() == 'USER_CONTRACT'
        target.leak_check.diagnostic.asText().contains('releases [object_1]')
        target.leak_check.target_reached.asBoolean()
        target.execution.stage_exit_code.asInt() == 0
        target.reachability_at_target.entry_root.ended_by_deallocation*.asInt() == [1]
    }

    def "FUNCTION_OWNED is a typed refusal in the report while the execution stays intact"() {
        given:
        def out = Files.createDirectories(work.resolve('function-owned'))

        when:
        def run = cli(['analyze-source', FREE_HEAD, '--joern-cli', JOERN, '--execute',
                       '--check-leaks', '--input-ownership', 'FUNCTION_OWNED', '--output-dir', out.toString()])
        def leak = run.result.targets[0].leak_check

        then:
        run.code == 0
        run.result.targets[0].execution.status.asText() == 'EXECUTED'
        leak.status.asText() == NOT_APPLICABLE.name()
        leak.ownership.asText() == 'FUNCTION_OWNED'
        !leak.applied.asBoolean()
        leak.refusal_reason.asText() == 'FUNCTION_OWNED_UNSUPPORTED'
        leak.ownership_source.asText() == 'USER_CONTRACT'
        leak.model_released_before_target*.asText() == ['object_1']
        leak.diagnostic.asText().contains('FUNCTION_OWNED is not supported in this version')
    }

    def "UNSPECIFIED ownership runs LeakSanitizer but the result is marked as no statement about input objects"() {
        given:
        def out = Files.createDirectories(work.resolve('unspecified'))

        when:
        def run = cli(['analyze-source', FREE_HEAD, '--joern-cli', JOERN, '--execute',
                       '--check-leaks', '--output-dir', out.toString()])
        def leak = run.result.targets[0].leak_check

        then:
        run.code == 0
        run.stderr.contains('--check-leaks without --input-ownership')
        leak.status.asText() in [OWNERSHIP_UNSPECIFIED.name(), REPORTED.name()]
        leak.ownership.asText() == 'UNSPECIFIED'
        leak.ownership_source.asText() == 'NOT_DEFINED'
        leak.contract_scope.asText() == 'WHOLE_CALL'
        leak.refusal_reason.isNull()
        leak.applied.asBoolean()
        leak.detect_leaks.asText() == '1'
        leak.availability.status.asText() == 'AVAILABLE'
        leak.status.asText() == OWNERSHIP_UNSPECIFIED.name() ? leak.diagnostic.asText().contains('not defined')
                : leak.diagnostic.asText().contains('ownership of the input objects is not defined')
    }

    def "a leak report at a reached target stays in the report and the exit codes stay apart"() {
        given:
        def out = Files.createDirectories(work.resolve('detach-unspecified'))

        when:
        def run = cli(['analyze-source', DETACH, '--joern-cli', JOERN, '--execute',
                       '--check-leaks', '--output-dir', out.toString()])
        def target = run.result.targets.find { it.target_id.asText() == 'detach@15:11' }
        def leak = target.leak_check

        then: 'the exit code of the CLI says that the experiment ran, whatever LeakSanitizer observed'
        run.code == 0
        target.execution.status.asText() == 'EXECUTED'
        target.execution.target_reach.asText() == 'REACHED'
        target.execution.sanitizer.asText() == 'NOT_REPORTED'
        target.execution.stage_outcome.asText() == 'TARGET_REACHED'
        leak.status.asText() in [REPORTED.name(), OWNERSHIP_UNSPECIFIED.name()]
        leak.ownership.asText() == 'UNSPECIFIED'
        leak.ownership_source.asText() == 'NOT_DEFINED'
        leak.target_reached.asBoolean()
        leak.applied.asBoolean()
        leak.detect_leaks.asText() == '1'
        leak.availability.status.asText() == 'AVAILABLE'

        and: 'with a report: the child exit code, the report lines and the count are kept, the ASan status is separate'
        if (leak.status.asText() == REPORTED.name()) {
            assert leak.exit_code.asInt() == 134
            assert target.execution.stage_exit_code.asInt() == 134
            assert leak.leaked_objects.asInt() == 1
            assert leak.leaked_bytes.asInt() == 16
            assert leak.report_lines*.asText().any { it.contains('ERROR: LeakSanitizer: detected memory leaks') }
            assert leak.report_lines*.asText().any { it.contains('SUMMARY: AddressSanitizer:') }
            assert leak.diagnostic.asText().contains('ownership of the input objects is not defined')
            assert Files.readString(out.resolve(leak.runtime_log.asText())).contains('ERROR: LeakSanitizer: detected memory leaks')
            assert Files.readString(out.resolve(leak.runtime_log.asText())).contains('HEAP_MAPPER_SOURCE_TARGET_REACHED')
        } else {
            assert leak.exit_code.asInt() == 0
            assert target.execution.stage_exit_code.asInt() == 0
            assert leak.leaked_objects.isNull()
            assert leak.report_lines.size() == 0
        }

        and: 'the model statement about the same target is separate from the LeakSanitizer observation'
        target.reachability_at_target.entry_root.became_unreachable*.asInt() == [3]
        target.reachability_at_target.function_state.became_unreachable.size() == 0
    }

    def "a run without the new options keeps the earlier report, harness and environment"() {
        given:
        def out = Files.createDirectories(work.resolve('default'))

        when:
        def run = cli(['analyze-source', GUARDED_CHAIN, '--joern-cli', JOERN, '--execute', '--output-dir', out.toString()])
        def target = run.result.targets.find { it.target_id.asText() == 'inspect_chain@20:18' }
        def bundle = out.resolve(target.artifacts.directory.asText())
        def metadata = new ObjectMapper().readTree(bundle.resolve('metadata.json').toFile())

        then:
        run.code == 0
        target.execution.status.asText() == 'EXECUTED'
        target.leak_check.status.asText() == NOT_REQUESTED.name()
        !target.leak_check.requested.asBoolean()
        target.leak_check.detect_leaks.asText() == '0'
        target.leak_check.ownership.asText() == 'UNSPECIFIED'
        target.leak_check.runtime_log.isNull()
        metadata.runtime_environment.ASAN_OPTIONS.asText().startsWith('detect_leaks=0')
        !Files.readString(bundle.resolve('harness.c')).contains('free(')
    }

    def "HARNESS_OWNED publishes a harness that releases every input object after the call and an environment with detect_leaks=1"() {
        given:
        def out = Files.createDirectories(work.resolve('harness-owned'))

        when:
        def run = cli(['analyze-source', GUARDED_CHAIN, '--joern-cli', JOERN, '--execute',
                       '--check-leaks', '--input-ownership', 'HARNESS_OWNED', '--output-dir', out.toString()])
        def target = run.result.targets.find { it.target_id.asText() == 'inspect_chain@20:18' }
        def bundle = out.resolve(target.artifacts.directory.asText())
        def metadata = new ObjectMapper().readTree(bundle.resolve('metadata.json').toFile())
        def harness = Files.readString(bundle.resolve('harness.c'))

        then:
        run.code == 0
        target.execution.status.asText() == 'EXECUTED'
        target.execution.target_reach.asText() == 'REACHED'
        target.execution.sanitizer.asText() == 'NOT_REPORTED'
        target.leak_check.status.asText() == NOT_REPORTED.name()
        harness.indexOf('inspect_chain(object_1);') < harness.indexOf('free(object_2);')
        harness.indexOf('free(object_2);') < harness.indexOf('free(object_1);')
        harness.split('free\\(', -1).length - 1 == 2
        metadata.runtime_environment.ASAN_OPTIONS.asText().startsWith('detect_leaks=1')
        metadata.stage_outcome.asText() == 'TARGET_REACHED'
        metadata.stage_exit_code.asInt() == 0
    }

    def "two HARNESS_OWNED runs of one example give the same leak result"() {
        given:
        def outs = [Files.createDirectories(work.resolve('repeat-1')), Files.createDirectories(work.resolve('repeat-2'))]

        when:
        def results = outs.collect { directory ->
            cli(['analyze-source', DETACH, '--joern-cli', JOERN, '--execute',
                 '--check-leaks', '--input-ownership', 'HARNESS_OWNED', '--output-dir', directory.toString()])
                    .result.targets.find { it.target_id.asText() == 'detach@15:11' }
        }

        then:
        results[0].leak_check == results[1].leak_check
        results[0].preparation.status == results[1].preparation.status
        results[0].preparation.structure_size == results[1].preparation.structure_size
        results[0].execution.status == results[1].execution.status
        results[0].execution.target_reach == results[1].execution.target_reach
        results[0].leak_check.status.asText() == NOT_REPORTED.name()
    }

    private Map cli(List args) {
        def stdout = Files.createTempFile(work, 'stdout-', '.json')
        def stderr = Files.createTempFile(work, 'stderr-', '.txt')
        def command = [Path.of(System.getProperty('java.home'), 'bin/java'),
                       '-Djdk.lang.Process.launchMechanism=VFORK', "-Djava.io.tmpdir=$work", '-cp',
                       System.getProperty('surefire.test.class.path', System.getProperty('java.class.path')),
                       'heapmapper.Main'] + args
        def builder = new ProcessBuilder(command.collect { it.toString() })
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        def process = builder.start()
        assert process.waitFor(5, TimeUnit.MINUTES)
        return [code: process.exitValue(), stderr: Files.readString(stderr),
                result: new ObjectMapper().readTree(stdout.toFile())]
    }
}
