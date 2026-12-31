package heapmapper.frontend

import com.fasterxml.jackson.databind.ObjectMapper
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@Requires({ System.getProperty('heapmapper.joern.cli') != null &&
    Files.isExecutable(Path.of('/usr/bin/clang')) })
class PointerInitializationCliSpec extends Specification {

    private static final String JOERN = System.getProperty('heapmapper.joern.cli')
    private static final String FIXTURES = 'src/test/resources/frontend/pointer-initialization/'

    @Shared
    Path work

    def setupSpec() {
        work = Files.createTempDirectory('heap-mapper-pointer-cli-')
    }

    def cleanupSpec() {
        if (work != null) {
            Files.walk(work).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    def "an uninitialized pointer use proven by the declaration facts is generated as a violation witness and executed"() {
        given:
        def out = Files.createDirectories(work.resolve('used-uninitialized'))

        when:
        def run = cli(['analyze-source', FIXTURES + 'decl_used_uninitialized.c', '--joern-cli', JOERN, '--execute',
                       '--output-dir', out.toString()])
        def target = run.result.targets.find { it.target_id.asText() == 'inspect_used_uninitialized@14:11' }

        then:
        run.code == 0
        target.preparation.status.asText() == 'GENERATED'
        target.preparation.reason_code.isNull()
        target.preparation.model_status.asText() == 'VIOLATION'
        target.preparation.model_violation_kind.asText() == 'UNINITIALIZED_POINTER_USE'
        target.preparation.structure_size.objects.asInt() == 1
        target.execution.status.asText() == 'EXECUTED'
        target.execution.compilation.asText() == 'SUCCEEDED'
        target.execution.run.asText() == 'COMPLETED'
        target.execution.target_reach.asText() == 'REACHED'
        target.execution.stage_outcome.asText() in ['NO_EXPECTED_DIAGNOSTIC', 'TARGET_ASAN_ERROR']
        target.execution.sanitizer.asText() in ['NOT_REPORTED', 'REPORTED']
        target.artifacts.reason_detail.asText() == 'NON_SAFE_MODEL_RESULT'
        run.stderr.contains('declaration facts were not read') == false
    }

    def "a pointer written through its address in a callee is refused with the address as the reason"() {
        given:
        def out = Files.createDirectories(work.resolve('pointer-write'))

        when:
        def run = cli(['analyze-source', FIXTURES + 'decl_pointer_write.c', '--joern-cli', JOERN, '--execute',
                       '--output-dir', out.toString()])
        def target = run.result.targets[0]

        then:
        run.code == 0
        target.target_id.asText() == 'inspect_pointer_write@18:11'
        target.preparation.status.asText() == 'UNSUPPORTED'
        target.preparation.reason_code.asText() == 'UNDETERMINED_DECLARATION_STATE'
        target.preparation.last_successful_stage.asText() == 'ENTRY_POINTER_RESOLUTION'
        target.preparation.diagnostic.asText().contains("pointer 'current' is read without any assignment on the path and its address is taken")
        target.preparation.model_status.isNull()
        target.execution.status.asText() == 'SKIPPED'
    }

    def "a correctly initialized local pointer keeps its SAFE model status in the report"() {
        given:
        def out = Files.createDirectories(work.resolve('null-init'))

        when:
        def run = cli(['analyze-source', FIXTURES + 'decl_null_init.c', '--joern-cli', JOERN, '--execute',
                       '--output-dir', out.toString()])
        def target = run.result.targets[0]

        then:
        run.code == 0
        target.target_id.asText() == 'inspect_null_init@18:11'
        target.preparation.status.asText() == 'GENERATED'
        target.preparation.model_status.asText() == 'SAFE'
        target.preparation.model_violation_kind.isNull()
        target.execution.stage_outcome.asText() == 'TARGET_REACHED'
        target.execution.stage_exit_code.asInt() == 0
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
