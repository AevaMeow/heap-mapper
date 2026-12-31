package heapmapper.execution

import spock.lang.Specification
import spock.lang.Unroll

import java.nio.file.Files
import java.nio.file.Path

import static heapmapper.execution.InputOwnership.FUNCTION_OWNED
import static heapmapper.execution.InputOwnership.HARNESS_OWNED
import static heapmapper.execution.InputOwnership.UNSPECIFIED
import static heapmapper.execution.LeakCheckStatus.INCOMPLETE
import static heapmapper.execution.LeakCheckStatus.NOT_APPLICABLE
import static heapmapper.execution.LeakCheckStatus.NOT_REPORTED
import static heapmapper.execution.LeakCheckStatus.OTHER_DIAGNOSTIC
import static heapmapper.execution.LeakCheckStatus.OWNERSHIP_UNSPECIFIED
import static heapmapper.execution.LeakCheckStatus.REPORTED
import static heapmapper.execution.LeakCheckStatus.TECHNICAL_FAILURE
import static heapmapper.execution.LeakCheckStatus.UNAVAILABLE
import static heapmapper.execution.LeakRefusalReason.FUNCTION_OWNED_UNSUPPORTED

@Unroll
class LeakSanitizerCheckSpec extends Specification {

    private static final Path LOGS = Path.of("src/test/resources/execution/leak-check")
    private static final LeakSanitizerAvailability.Probe AVAILABLE =
            new LeakSanitizerAvailability.Probe(LeakSanitizerAvailability.Status.AVAILABLE, "control program ok")

    def "the genuine LeakSanitizer output of the isolated probe #file is recognised as a report of #objects object(s) and #bytes byte(s)"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), AVAILABLE, false,
                new NativeTools.Exit(134, false, false), log(file))

        then:
        result.status() == REPORTED
        result.applied()
        result.leakedObjects() == objects
        result.leakedBytes() == bytes
        result.reportLines().first().contains("ERROR: LeakSanitizer: detected memory leaks")
        result.reportLines().last().startsWith("SUMMARY: AddressSanitizer: " + bytes + " byte(s) leaked")
        result.diagnostic().contains(objects + " leaked object(s)")
        result.diagnostic().contains("in this run")
        result.diagnostic().contains("not attributed to a model object")

        where:
        file                  | objects | bytes
        "single-leak.lsan.txt" | 1       | 16
        "leaky-list.lsan.txt"  | 1       | 16
    }

    def "a report received under UNSPECIFIED ownership is kept together with the undefined contract"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(UNSPECIFIED), AVAILABLE, true,
                new NativeTools.Exit(134, false, false), log("single-leak.lsan.txt"))

        then:
        result.status() == REPORTED
        result.requested()
        result.applied()
        result.ownership() == UNSPECIFIED
        result.targetReached()
        result.exitCode() == 134
        result.leakedObjects() == 1
        result.leakedBytes() == 16
        result.reportLines().size() > 1
        result.diagnostic().contains("LeakSanitizer reported 1 leaked object(s), 16 byte(s) in this run")
        result.diagnostic().contains("ownership of the input objects is not defined")
        result.diagnostic().contains("not a statement about them")
    }

    def "a report with direct and indirect leaks is summed up (#description text)"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), AVAILABLE, false,
                new NativeTools.Exit(23, false, false), output)

        then:
        result.status() == REPORTED
        result.leakedObjects() == 3
        result.leakedBytes() == 48
        result.reportLines().size() == 10
        result.reportLines()*.contains("leak of").count { it } == 2

        where:
        description                            | output
        "synthetic text built in the genuine format" | "==7==ERROR: LeakSanitizer: detected memory leaks\n\nDirect leak of 16 byte(s) in 1 object(s) allocated from:\n    #0 0x1 in __interceptor_malloc\n    #1 0x2 in main prog.c:10:20\n\nIndirect leak of 32 byte(s) in 2 object(s) allocated from:\n    #0 0x1 in __interceptor_malloc\n    #1 0x2 in main prog.c:11:20\nSUMMARY: AddressSanitizer: 48 byte(s) leaked in 3 allocation(s).\n"
    }

    def "a report without the summary line is counted from its leak lines"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), AVAILABLE, true,
                new NativeTools.Exit(23, false, false),
                "==9==ERROR: LeakSanitizer: detected memory leaks\nDirect leak of 16 byte(s) in 1 object(s)\nIndirect leak of 32 byte(s) in 2 object(s)\n")

        then:
        result.status() == REPORTED
        result.leakedObjects() == 3
        result.leakedBytes() == 48
        result.targetReached()
    }

    def "a clean run with the ownership #ownership ends as #status and says #statement"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(ownership), AVAILABLE, true,
                new NativeTools.Exit(0, false, false), log("clean-list.txt"))

        then:
        result.status() == status
        result.applied()
        result.targetReached()
        result.exitCode() == 0
        result.leakedObjects() == null
        result.reportLines().isEmpty()
        result.diagnostic().contains(statement)
        result.diagnostic().contains("not a proof that no leak exists")

        where:
        ownership     | status               | statement
        HARNESS_OWNED | NOT_REPORTED         | "user contract for the whole call, the model covers the path up to the target only"
        UNSPECIFIED   | OWNERSHIP_UNSPECIFIED | "ownership of the input objects is not defined, so this is not a statement about them"
    }

    def "a clean run that did not reach the target keeps the observation and names the target"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), AVAILABLE, false,
                new NativeTools.Exit(0, false, false), log("clean-list.txt"))

        then:
        result.status() == NOT_REPORTED
        result.targetReached() == false
        result.diagnostic().contains("the target was not reached in this run")
    }

    def "an AddressSanitizer error is another diagnostic and never a leak report"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(UNSPECIFIED), AVAILABLE, false,
                new NativeTools.Exit(134, false, false), log("asan-double-free.txt"))

        then:
        result.status() == OTHER_DIAGNOSTIC
        result.applied()
        result.leakedObjects() == null
        result.reportLines().isEmpty()
        !result.diagnostic().contains("HARNESS_OWNED")
    }

    def "an AddressSanitizer error under HARNESS_OWNED points to the limits of the contract check"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), AVAILABLE, true,
                new NativeTools.Exit(134, false, false), log("asan-double-free.txt"))

        then:
        result.status() == OTHER_DIAGNOSTIC
        result.applied()
        result.exitCode() == 134
        result.diagnostic().contains("under HARNESS_OWNED a double-free report after the call may mean")
        result.diagnostic().contains("up to the target does not show")
    }

    def "an interrupted run is #status: #description"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), toolchain, true, exit, output)

        then:
        result.status() == status
        result.applied() == applied
        result.targetReached() == true
        result.leakedObjects() == null

        where:
        description                      | toolchain                                   | exit                             | output                      | status    | applied
        "timeout"                        | AVAILABLE                                   | new NativeTools.Exit(124, true, false) | ""                          | INCOMPLETE | true
        "output limit exceeded"          | AVAILABLE                                   | new NativeTools.Exit(0, false, true)  | ""                          | INCOMPLETE | true
        "exit code without a report"     | AVAILABLE                                   | new NativeTools.Exit(7, false, false) | ""                          | INCOMPLETE | true
        "terminated by a signal"         | AVAILABLE                                   | new NativeTools.Exit(134, false, false) | ""                          | INCOMPLETE | true
        "not started by the loader"      | AVAILABLE                                   | new NativeTools.Exit(127, false, false) | "error while loading shared libraries: libfoo.so.1: cannot open shared object file" | INCOMPLETE | true
        "compiler without LeakSanitizer" | probe(LeakSanitizerAvailability.Status.UNSUPPORTED_FLAGS) | new NativeTools.Exit(0, false, false) | ""                          | UNAVAILABLE | false
        "runtime without LeakSanitizer"  | AVAILABLE                                   | new NativeTools.Exit(0, false, false) | "==1==LeakSanitizer is not supported on this platform!\n" | UNAVAILABLE | false
    }

    def "a leak header under an exceeded output limit is not a report"() {
        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), AVAILABLE, true,
                new NativeTools.Exit(153, false, true),
                "==1==ERROR: LeakSanitizer: detected memory leaks\nDirect leak of 16 byte(s) in 1 object(s)\n")

        then:
        result.status() == INCOMPLETE
        result.outputLimitExceeded()
        result.leakedObjects() == null
        result.reportLines().isEmpty()
        result.diagnostic().contains("exceeded the configured limit")
    }

    def "an unavailable toolchain names its category and its reason"() {
        given:
        def missing = new LeakSanitizerAvailability.Probe(LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING,
                "the sanitizer runtime library is not linked: /usr/bin/ld: cannot find -lclang_rt.asan-x86_64")

        when:
        def result = LeakSanitizerCheck.evaluate(pending(HARNESS_OWNED), missing, true,
                new NativeTools.Exit(0, false, false), log("clean-list.txt"))

        then:
        result.status() == UNAVAILABLE
        !result.applied()
        result.targetReached()
        result.exitCode() == 0
        result.diagnostic() == LeakSanitizerCheck.unavailable(missing)
        result.diagnostic().startsWith("LeakSanitizer is not available (RUNTIME_LIBRARY_MISSING): the sanitizer runtime library is not linked: /usr/bin/ld: cannot find")
        result.diagnostic().endsWith("; the run was not a leak check")
        result.availability() == null

        and:
        LeakSanitizerCheck.unavailable(null).contains("the toolchain was not checked")
    }

    def "the facts known before the run survive every outcome of the evaluation"() {
        given:
        def pending = LeakCheckResult.pending(HARNESS_OWNED, ["object_2"]).withAvailability(AVAILABLE)

        expect:
        def reported = LeakSanitizerCheck.evaluate(pending, AVAILABLE, true, new NativeTools.Exit(134, false, false), log("single-leak.lsan.txt"))
        reported.modelReleasedInputObjects() == ["object_2"]
        reported.availability() == AVAILABLE
        reported.refusalReason() == null
        reported.requested()

        and:
        def clean = LeakSanitizerCheck.evaluate(pending, AVAILABLE, true, new NativeTools.Exit(0, false, false), "")
        clean.modelReleasedInputObjects() == ["object_2"]
        clean.availability() == AVAILABLE
        clean.diagnostic().contains("user contract for the whole call")
    }

    def "the check is not applied when it was not requested or not applicable"() {
        expect:
        LeakCheckResult.NOT_REQUESTED.status() == LeakCheckStatus.NOT_REQUESTED
        !LeakCheckResult.NOT_REQUESTED.requested()
        pending(FUNCTION_OWNED).status() == TECHNICAL_FAILURE
        pending(FUNCTION_OWNED).requested()
        !pending(FUNCTION_OWNED).applied()

        and:
        def refused = LeakCheckResult.pending(FUNCTION_OWNED, ["object_1"]).refused(FUNCTION_OWNED_UNSUPPORTED, "refused")
        refused.status() == NOT_APPLICABLE
        !refused.applied()
        refused.refusalReason() == FUNCTION_OWNED_UNSUPPORTED
        refused.modelReleasedInputObjects() == ["object_1"]

        when:
        new LeakCheckResult(NOT_APPLICABLE, true, false, FUNCTION_OWNED, null, null, false, false,
                null, null, List.of(), null, null, List.of(), "refused without a reason")

        then:
        thrown(IllegalArgumentException)

        when:
        new LeakCheckResult(REPORTED, true, true, HARNESS_OWNED, true, 23, false, false,
                1, 16, List.of(), FUNCTION_OWNED_UNSUPPORTED, null, List.of(), "a reason without a refusal")

        then:
        thrown(IllegalArgumentException)
    }

    def "the text primitives distinguish leak, other diagnostics and the platform"() {
        expect:
        LeakSanitizerCheck.leakReported(log("single-leak.lsan.txt"))
        !LeakSanitizerCheck.leakReported(log("asan-double-free.txt"))
        !LeakSanitizerCheck.leakReported(log("clean-list.txt"))
        LeakSanitizerCheck.otherDiagnostic(log("asan-double-free.txt"))
        !LeakSanitizerCheck.otherDiagnostic(log("single-leak.lsan.txt"))
        LeakSanitizerCheck.unsupportedPlatform("==1==LeakSanitizer is not supported on this platform!")
        !LeakSanitizerCheck.unsupportedPlatform(log("clean-list.txt"))
    }

    def "ownership values are parsed explicitly and nothing is inferred"() {
        expect:
        LeakCheckMode.ownership("unspecified") == UNSPECIFIED
        LeakCheckMode.ownership("HARNESS_OWNED") == HARNESS_OWNED
        LeakCheckMode.ownership("function_owned") == FUNCTION_OWNED
        LeakCheckMode.OFF.requested() == false
        LeakCheckMode.OFF.ownership() == UNSPECIFIED
        !LeakCheckMode.OFF.harnessReleasesInputs()
        new LeakCheckMode(true, HARNESS_OWNED).harnessReleasesInputs()
        !new LeakCheckMode(true, FUNCTION_OWNED).harnessReleasesInputs()

        when:
        LeakCheckMode.ownership("FREE")

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("unsupported --input-ownership 'FREE'")
    }

    def "the result keeps the facts of the run and rejects nulls"() {
        when:
        new LeakCheckResult(REPORTED, true, true, HARNESS_OWNED, true, 23, false, false,
                1, 16, null, null, null, List.of(), "text")

        then:
        thrown(NullPointerException)

        when:
        def result = LeakCheckResult.pending(HARNESS_OWNED, List.of())
                .withReport(1, 16, List.of("line"), "text")
                .ended(true, 23, false, false)

        then:
        result.status() == REPORTED
        result.requested()
        result.applied()
        result.ownership() == HARNESS_OWNED
        result.targetReached()
        result.exitCode() == 23
        result.leakedObjects() == 1
        result.leakedBytes() == 16
        result.reportLines() == ["line"]
        result.availability() == null
    }

    private static LeakCheckResult pending(InputOwnership ownership) {
        LeakCheckResult.pending(ownership, List.of())
    }

    private static LeakSanitizerAvailability.Probe probe(LeakSanitizerAvailability.Status status) {
        new LeakSanitizerAvailability.Probe(status, "detail of " + status)
    }

    private static String log(String name) {
        Files.readString(LOGS.resolve(name))
    }
}
