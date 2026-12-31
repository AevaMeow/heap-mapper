package heapmapper.execution

import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration

@Unroll
class LeakSanitizerAvailabilitySpec extends Specification {

    private static final Duration TIMEOUT = Duration.ofSeconds(7)

    def "the control program allocates one block and releases it"() {
        expect:
        def program = LeakSanitizerAvailability.CONTROL_SOURCE
        program.contains("malloc(64)")
        program.contains("free(block)")
        program.readLines().findAll { it.contains("malloc(") }.size() == 1
        program.readLines().findAll { it.contains("free(") }.size() == 1
        LeakSanitizerAvailability.CONTROL_NAME == "leak-check-control"
    }

    def "the compilation of the control program is classified as #status when #situation"() {
        when:
        def probe = LeakSanitizerAvailability.compilationFailure(
                new NativeTools.Captured(code, "", text, timedOut, limit), TIMEOUT)

        then:
        (probe == null ? null : probe.status()) == status

        where:
        situation                      | code | text                                                                                   | timedOut | limit | status
        "it succeeds"                  | 0    | ""                                                                                     | false    | false | null
        "it warns but succeeds"        | 0    | "control.c:1:1: warning: something [-Wsomething]\n1 warning generated."                 | false    | false | null
        "the compiler is missing"      | 127  | "sh: 1: /nonexistent/clang: not found\n"                                                | false    | false | LeakSanitizerAvailability.Status.COMPILER_MISSING
        "the compiler is not executable" | 126 | "sh: 1: /opt/clang: Permission denied\n"                                             | false    | false | LeakSanitizerAvailability.Status.COMPILER_MISSING
        "the sanitizer flag is unsupported" | 1 | "clang: error: unsupported option '-fsanitize=address' for target 'x86_64-linux-gnu'\n" | false | false | LeakSanitizerAvailability.Status.UNSUPPORTED_FLAGS
        "the sanitizer flag is unknown" | 1   | "gcc: error: unrecognized command line option '-fsanitize=address'; did you mean '-fsanitize-undefined-trap-on-error'?\n" | false | false | LeakSanitizerAvailability.Status.UNSUPPORTED_FLAGS
        "the runtime archive is missing (genuine Clang text)" | 1 | "/usr/bin/ld: cannot find /usr/lib/llvm-14/lib/clang/14.0.0/lib/linux/libclang_rt.asan-x86_64.a: No such file or directory\nclang: error: linker command failed with exit code 1 (use -v to see invocation)\n" | false | false | LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING
        "the linker cannot find the runtime library by name" | 1 | "/usr/bin/ld: cannot find -lclang_rt.asan-x86_64: No such file or directory\nclang: error: linker command failed with exit code 1\n" | false | false | LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING
        "the GCC runtime is missing" | 1 | "/usr/bin/ld: cannot find -lasan: No such file or directory\ncollect2: error: ld returned 1 exit status\n" | false | false | LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING
        "the runtime symbols are unresolved" | 1 | "/usr/bin/ld: build/control.o: in function `main':\ncontrol.c:(.text+0x5): undefined reference to `__asan_init'\ncollect2: error: ld returned 1 exit status\n" | false | false | LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING
        "another object is missing in the link step" | 1 | "/usr/bin/ld: cannot find crt1.o: No such file or directory\ncollect2: error: ld returned 1 exit status\n" | false | false | LeakSanitizerAvailability.Status.LINK_ERROR
        "the control program does not compile for another reason" | 1 | "control.c:4:23: error: expected ';' after expression\n" | false | false | LeakSanitizerAvailability.Status.COMPILE_ERROR
        "the compiler output exceeds the limit" | 1 | ""                                                                           | false    | true  | LeakSanitizerAvailability.Status.COMPILE_ERROR
        "the compiler times out"       | 124  | ""                                                                                     | true     | false | LeakSanitizerAvailability.Status.TIMEOUT
    }

    def "the run of the control program is classified as #status when #situation"() {
        when:
        def probe = LeakSanitizerAvailability.controlFailure(
                new NativeTools.Captured(code, "", text, timedOut, limit), TIMEOUT)

        then:
        probe.status() == status
        probe.available() == (status == LeakSanitizerAvailability.Status.AVAILABLE)
        probe.detail().startsWith(detail)

        where:
        situation                     | code | text                                                                        | timedOut | limit | status                                          | detail
        "it ends with exit code 0"    | 0    | ""                                                                          | false    | false | LeakSanitizerAvailability.Status.AVAILABLE     | "the control program was compiled, linked and run with detect_leaks=1"
        "the runtime reports a missing platform support" | 0 | "==1==LeakSanitizer is not supported on this platform!\n"             | false    | false | LeakSanitizerAvailability.Status.TOOL_UNAVAILABLE | "the sanitizer runtime reports: ==1==LeakSanitizer is not supported"
        "the runtime library cannot be loaded" | 127 | "./leak-check-control: error while loading shared libraries: libasan.so.5: cannot open shared object file: No such file or directory\n" | false | false | LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING | "the sanitizer runtime library cannot be loaded"
        "another library cannot be loaded" | 127 | "./leak-check-control: error while loading shared libraries: libfoo.so.1: cannot open shared object file\n" | false | false | LeakSanitizerAvailability.Status.START_ERROR   | "the control program did not start: exit code 127; "
        "the interpreter is missing"  | 127  | "setsid: failed to execute ./leak-check-control: No such file or directory\n" | false    | false | LeakSanitizerAvailability.Status.START_ERROR   | "the control program did not start: exit code 127; "
        "the file cannot be executed" | 126  | "setsid: failed to execute ./leak-check-control: Permission denied\n"        | false    | false | LeakSanitizerAvailability.Status.START_ERROR   | "the control program did not start: exit code 126; "
        "it is terminated by a signal" | 143 | ""                                                                          | false    | false | LeakSanitizerAvailability.Status.START_ERROR   | "the control program was terminated by a signal: exit code 143"
        "the runtime aborts at start" | 134  | ""                                                                          | false    | false | LeakSanitizerAvailability.Status.START_ERROR   | "the control program was terminated by a signal: exit code 134"
        "the runtime reports an error for the clean program" | 1 | "==1==ERROR: AddressSanitizer: CHECK failed: asan_poisoning.cpp:42 \"((AddrIsInMem(a)))\"\n" | false | false | LeakSanitizerAvailability.Status.TOOL_UNAVAILABLE | "the sanitizer runtime reported an error for the clean control program"
        "the clean program gets a leak report" | 134 | "==1==ERROR: LeakSanitizer: detected memory leaks\n\nSUMMARY: AddressSanitizer: 16 byte(s) leaked in 1 allocation(s).\n" | false | false | LeakSanitizerAvailability.Status.TOOL_UNAVAILABLE | "the sanitizer runtime reported an error for the clean control program"
        "its own check fails"         | 2    | ""                                                                          | false    | false | LeakSanitizerAvailability.Status.CONTROL_FAILED | "the control program ended with exit code 2"
        "it exceeds the output limit" | 153  | ""                                                                          | false    | true  | LeakSanitizerAvailability.Status.CONTROL_FAILED | "the control program exceeded the output limit"
        "it times out"                | 124  | ""                                                                          | true     | false | LeakSanitizerAvailability.Status.TIMEOUT        | "the control program exceeded PT7S"
    }

    def "the statuses distinguish the eight requested outcomes and two residuals"() {
        expect:
        LeakSanitizerAvailability.Status.values() as List == [
                LeakSanitizerAvailability.Status.AVAILABLE,
                LeakSanitizerAvailability.Status.COMPILER_MISSING,
                LeakSanitizerAvailability.Status.UNSUPPORTED_FLAGS,
                LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING,
                LeakSanitizerAvailability.Status.LINK_ERROR,
                LeakSanitizerAvailability.Status.COMPILE_ERROR,
                LeakSanitizerAvailability.Status.START_ERROR,
                LeakSanitizerAvailability.Status.TOOL_UNAVAILABLE,
                LeakSanitizerAvailability.Status.CONTROL_FAILED,
                LeakSanitizerAvailability.Status.TIMEOUT]
        LeakSanitizerAvailability.Status.values().findAll { !new LeakSanitizerAvailability.Probe(it, "x").available() }.size() == 9

        when:
        new LeakSanitizerAvailability.Probe(null, "text")

        then:
        thrown(NullPointerException)

        when:
        new LeakSanitizerAvailability.Probe(LeakSanitizerAvailability.Status.AVAILABLE, null)

        then:
        thrown(NullPointerException)
    }

    def "the compiler output is reduced to its first meaningful line"() {
        expect:
        LeakSanitizerAvailability.firstLine("\n\n  /usr/bin/ld: cannot find crt1.o: No such file or directory  \ncollect2: error\n") ==
                "/usr/bin/ld: cannot find crt1.o: No such file or directory"
        LeakSanitizerAvailability.firstLine("") == ""
        LeakSanitizerAvailability.firstLine("x" * 300).length() == 243
    }
}
