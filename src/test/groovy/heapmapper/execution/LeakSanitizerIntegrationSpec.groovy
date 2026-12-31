package heapmapper.execution

import spock.lang.Requires
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

import static heapmapper.execution.InputOwnership.HARNESS_OWNED
import static heapmapper.execution.LeakCheckStatus.NOT_REPORTED
import static heapmapper.execution.LeakCheckStatus.REPORTED

@Requires({ Files.isExecutable(Path.of('/usr/bin/clang')) })
class LeakSanitizerIntegrationSpec extends Specification {

    private static final Path PROBES = Path.of('src/test/resources/execution/leak-check')
    private static final long LIMIT = 4 * 1024 * 1024

    @TempDir
    Path workspace

    @Requires({ System.getenv('HEAP_MAPPER_LEAK_PROBE') == null || !System.getenv('HEAP_MAPPER_LEAK_PROBE').startsWith('detect_leaks=0') })
    def "a real run of the probe #probe with detect_leaks=1 (process environment only) ends as #status"() {
        given:
        def configuration = new ExecutableTestConfiguration('/usr/bin/clang', java.time.Duration.ofSeconds(10),
                java.time.Duration.ofSeconds(20), java.time.Duration.ofSeconds(5), LIMIT, 512L * 1024 * 1024)
        def binary = workspace.resolve('probe-binary')
        def stdout = workspace.resolve('stdout.log')
        def stderr = workspace.resolve('stderr.log')
        def source = PROBES.resolve(probe).toAbsolutePath()

        when:
        def compilation = NativeTools.run(NativeTools.compile(configuration.compiler(), false, null,
                source, binary), workspace, [:], configuration.compilationTimeout(), LIMIT, stdout, stderr)
        def exit = NativeTools.run([binary.toString()], workspace, configuration.runtimeEnvironment(true),
                configuration.executionTimeout(), LIMIT, stdout, stderr)
        def output = Files.readString(stdout) + Files.readString(stderr)
        def result = LeakSanitizerCheck.evaluate(pending(), AVAILABLE, true, exit, output)

        then:
        compilation.code() == 0
        result.status() == status
        result.applied()
        result.leakedObjects() == objects
        result.leakedBytes() == bytes

        where:
        probe          | status       | objects | bytes
        'leaky_list.c' | REPORTED     | 1       | 16
        'clean_list.c' | NOT_REPORTED | null    | null
    }

    def "the same probes run with the default environment never produce a leak report"() {
        given:
        def configuration = new ExecutableTestConfiguration('/usr/bin/clang', java.time.Duration.ofSeconds(10),
                java.time.Duration.ofSeconds(20), java.time.Duration.ofSeconds(5), LIMIT, 512L * 1024 * 1024)
        def binary = workspace.resolve('probe-binary')
        def stdout = workspace.resolve('stdout.log')
        def stderr = workspace.resolve('stderr.log')

        when:
        def compilation = NativeTools.run(NativeTools.compile(configuration.compiler(), false, null,
                PROBES.resolve(probe).toAbsolutePath(), binary), workspace, [:],
                configuration.compilationTimeout(), LIMIT, stdout, stderr)
        def exit = NativeTools.run([binary.toString()], workspace, configuration.runtimeEnvironment(),
                configuration.executionTimeout(), LIMIT, stdout, stderr)
        def output = Files.readString(stdout) + Files.readString(stderr)

        then:
        compilation.code() == 0
        exit.code() == 0
        !LeakSanitizerCheck.leakReported(output)

        where:
        probe << ['leaky_list.c', 'clean_list.c']
    }

    def "the compilation flags of the stage enable AddressSanitizer, which includes LeakSanitizer on this platform"() {
        expect:
        def argv = NativeTools.compile('/usr/bin/clang', false, null, Path.of('harness.c'), Path.of('program'))
        argv.contains('-fsanitize=address')
        !argv.contains('-fsanitize-recover=any')
    }

    def "the real toolchain passes the toolchain check once and the result is reused"() {
        given:
        def configuration = new ExecutableTestConfiguration('/usr/bin/clang', java.time.Duration.ofSeconds(10),
                java.time.Duration.ofSeconds(20), java.time.Duration.ofSeconds(5), LIMIT, 512L * 1024 * 1024)
        def environment = System.getenv()
        def availability = new LeakSanitizerAvailability()

        when:
        def first = availability.check(configuration, workspace)
        def second = availability.check(configuration, workspace.resolve('another'))

        then:
        first.status() == LeakSanitizerAvailability.Status.AVAILABLE
        first.available()
        first.detail().contains('exit code 0, no sanitizer report')
        first == second
        first === second
        System.getenv() == environment
        !environment.containsKey('ASAN_OPTIONS') || environment.get('ASAN_OPTIONS') == System.getenv('ASAN_OPTIONS')

        and: 'the control program left nothing in the workspace'
        !Files.exists(workspace.resolve('leak-check-control'))
        !Files.exists(workspace.resolve('leak-check-control.c'))
    }

    def "the toolchain check names a compiler that does not exist"() {
        given:
        def configuration = new ExecutableTestConfiguration(workspace.resolve('missing-clang').toString(),
                java.time.Duration.ofSeconds(10), java.time.Duration.ofSeconds(20), java.time.Duration.ofSeconds(5),
                LIMIT, 512L * 1024 * 1024)

        when:
        def probe = new LeakSanitizerAvailability().check(configuration, workspace)

        then:
        probe.status() == LeakSanitizerAvailability.Status.COMPILER_MISSING
        !probe.available()
        probe.detail().startsWith('the compiler cannot be started: ')
    }

    private static final LeakSanitizerAvailability.Probe AVAILABLE =
            new LeakSanitizerAvailability.Probe(LeakSanitizerAvailability.Status.AVAILABLE, 'control program ok')

    private static LeakCheckResult pending() {
        LeakCheckResult.pending(HARNESS_OWNED, [])
    }
}
