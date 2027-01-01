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
class ObjectLifetimeCliSpec extends Specification {

    private static final String JOERN = System.getProperty('heapmapper.joern.cli')
    private static final String FIXTURES = 'src/test/resources/frontend/object-lifetime/'

    @Shared
    Path work

    def setupSpec() {
        work = Files.createTempDirectory('heap-mapper-lifetime-cli-')
    }

    def cleanupSpec() {
        if (work != null) {
            Files.walk(work).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    def "#fixture: the report separates the model verdict from the ASan observation of the generated program"() {
        given:
        def out = Files.createDirectories(work.resolve(name))

        when:
        def run = cli(['analyze-source', FIXTURES + fixture, '--joern-cli', JOERN, '--execute',
                       '--output-dir', out.toString()])
        def target = run.result.targets.find { it.target_id.asText() == "${function}@${line}:${column}" }

        then:
        run.code == 0
        target.preparation.status.asText() == preparation
        target.preparation.reason_code.isNull() || target.preparation.reason_code.asText() == reason
        target.preparation.model_status.isNull() || target.preparation.model_status.asText() == model
        target.preparation.model_violation_kind.isNull() || target.preparation.model_violation_kind.asText() == kind
        target.preparation.diagnostic.isNull() || target.preparation.diagnostic.asText().contains(diagnostic)
        target.execution.status.asText() == execution
        target.execution.target_reach.asText() == reach
        target.execution.sanitizer.asText() == asan
        target.execution.stage_outcome.isNull() || target.execution.stage_outcome.asText() == outcome
        target.execution.observed_error_kind.isNull() || target.execution.observed_error_kind.asText() == kind
        target.execution.stage_exit_code.isNull() || target.execution.stage_exit_code.asInt() == exitCode

        where:
        fixture                | function                | line | column | name              | preparation  | reason                 | model       | kind                  | diagnostic                                     | execution | reach         | asan          | outcome            | exitCode
        'use_after_scope.c'    | 'after_scope'           | 21   | 11     | 'use-after-scope' | 'GENERATED'  | null                   | 'VIOLATION' | 'USE_AFTER_SCOPE_EXIT' | null                                           | 'EXECUTED' | 'REACHED'    | 'REPORTED'    | 'TARGET_ASAN_ERROR' | 134
        'double_free_alias.c'  | 'release_alias_twice'   | 15   | 5      | 'double-free'      | 'GENERATED'  | null                   | 'VIOLATION' | 'DOUBLE_FREE'          | null                                           | 'EXECUTED' | 'REACHED'    | 'REPORTED'    | 'TARGET_ASAN_ERROR' | 134
        'free_null.c'          | 'release_null'          | 14   | 5      | 'free-null'       | 'GENERATED'  | null                   | 'SAFE'      | null                   | null                                           | 'EXECUTED' | 'REACHED'    | 'NOT_REPORTED' | 'TARGET_REACHED'  | 0
        'free_local.c'         | 'free_local'            | 15   | 5      | 'free-local'      | 'UNSUPPORTED' | 'BACKEND_UNSUPPORTED' | null        | null                   | 'free does not apply to the AUTOMATIC object' | 'SKIPPED' | 'NOT_ATTEMPTED' | 'NOT_ATTEMPTED' | null              | null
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
