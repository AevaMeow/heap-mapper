package heapmapper.execution;

import java.util.List;
import java.util.Objects;

/** Observation of one LeakSanitizer run; independent of the model and of the ASan classification. */
public record LeakCheckResult(
        LeakCheckStatus status,
        boolean requested,
        boolean applied,
        InputOwnership ownership,
        Boolean targetReached,
        Integer exitCode,
        boolean timedOut,
        boolean outputLimitExceeded,
        Integer leakedObjects,
        Integer leakedBytes,
        List<String> reportLines,
        LeakRefusalReason refusalReason,
        LeakSanitizerAvailability.Probe availability,
        List<String> modelReleasedInputObjects,
        String diagnostic) {

    public static final LeakCheckResult NOT_REQUESTED = new LeakCheckResult(
            LeakCheckStatus.NOT_REQUESTED, false, false, InputOwnership.UNSPECIFIED,
            null, null, false, false, null, null, List.of(), null, null, List.of(),
            "leak check was not requested");

    public LeakCheckResult {
        Objects.requireNonNull(status, "leak check status");
        Objects.requireNonNull(ownership, "input ownership");
        reportLines = List.copyOf(Objects.requireNonNull(reportLines, "leak report lines"));
        modelReleasedInputObjects = List.copyOf(
                Objects.requireNonNull(modelReleasedInputObjects, "modelled released input objects"));
        Objects.requireNonNull(diagnostic, "leak check diagnostic");
        if (refusalReason != null && status != LeakCheckStatus.NOT_APPLICABLE) {
            throw new IllegalArgumentException("a refusal reason requires the status NOT_APPLICABLE");
        }
        if (status == LeakCheckStatus.NOT_APPLICABLE && refusalReason == null && requested) {
            throw new IllegalArgumentException("a requested check that is not applicable names its reason");
        }
    }

    public static LeakCheckResult pending(InputOwnership ownership, List<String> modelReleasedInputObjects) {
        return new LeakCheckResult(LeakCheckStatus.TECHNICAL_FAILURE, true, false, ownership,
                null, null, false, false, null, null, List.of(), null, null, modelReleasedInputObjects,
                "the leak check was requested but did not reach the run");
    }

    public LeakCheckResult ended(Boolean targetReached, Integer exitCode, boolean timedOut,
                                 boolean outputLimitExceeded) {
        return new LeakCheckResult(status, requested, applied, ownership, targetReached, exitCode,
                timedOut, outputLimitExceeded, leakedObjects, leakedBytes, reportLines, refusalReason,
                availability, modelReleasedInputObjects, diagnostic);
    }

    public LeakCheckResult withStatus(LeakCheckStatus next, boolean nextApplied, String nextDiagnostic) {
        return new LeakCheckResult(next, requested, nextApplied, ownership, targetReached, exitCode,
                timedOut, outputLimitExceeded, leakedObjects, leakedBytes, reportLines, refusalReason,
                availability, modelReleasedInputObjects, nextDiagnostic);
    }

    public LeakCheckResult refused(LeakRefusalReason reason, String nextDiagnostic) {
        return new LeakCheckResult(LeakCheckStatus.NOT_APPLICABLE, requested, false, ownership,
                targetReached, exitCode, timedOut, outputLimitExceeded, leakedObjects, leakedBytes,
                reportLines, Objects.requireNonNull(reason, "refusal reason"), availability,
                modelReleasedInputObjects, nextDiagnostic);
    }

    public LeakCheckResult withAvailability(LeakSanitizerAvailability.Probe probe) {
        return new LeakCheckResult(status, requested, applied, ownership, targetReached, exitCode,
                timedOut, outputLimitExceeded, leakedObjects, leakedBytes, reportLines, refusalReason,
                Objects.requireNonNull(probe, "availability probe"), modelReleasedInputObjects, diagnostic);
    }

    public LeakCheckResult withReport(
            int objects, int bytes, List<String> lines, String nextDiagnostic) {
        return new LeakCheckResult(LeakCheckStatus.REPORTED, requested, true, ownership, targetReached,
                exitCode, timedOut, outputLimitExceeded, objects, bytes, lines, refusalReason,
                availability, modelReleasedInputObjects, nextDiagnostic);
    }
}
