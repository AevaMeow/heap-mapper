package heapmapper.pipeline;

import heapmapper.cpg.TargetPoint;
import heapmapper.execution.ExecutableTestResult;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Independent preparation and execution observations for a target batch. */
public record SourceTargetExecutionResult(List<TargetResult> entries) {

    public enum Status {
        SKIPPED,
        EXECUTED,
        UNSUPPORTED,
        TECHNICAL_FAILURE
    }

    public enum CompilationStatus {
        NOT_ATTEMPTED,
        SUCCEEDED,
        FAILED,
        UNKNOWN
    }

    public enum RunStatus {
        NOT_ATTEMPTED,
        COMPLETED,
        UNKNOWN
    }

    public enum TargetReachStatus {
        NOT_ATTEMPTED,
        REACHED,
        NOT_REACHED,
        NOT_OBSERVED,
        UNKNOWN
    }

    public enum PathVerificationStatus {
        NOT_ATTEMPTED,
        PATH_NOT_VERIFIED
    }

    public enum SanitizerStatus {
        NOT_ATTEMPTED,
        REPORTED,
        NOT_REPORTED,
        UNKNOWN
    }

    public enum DiagnosticCorrelation {
        NOT_ATTEMPTED,
        MATCHED_TARGET,
        NOT_MATCHED_TARGET,
        NO_DIAGNOSTIC,
        UNKNOWN
    }

    public SourceTargetExecutionResult {
        entries = List.copyOf(Objects.requireNonNull(entries, "source target execution entries"));
    }

    public record TargetResult(
            String targetId,
            TargetPoint target,
            SourceTargetBatchResult.TargetResult preparation,
            Status status,
            CompilationStatus compilationStatus,
            RunStatus runStatus,
            TargetReachStatus targetReachStatus,
            PathVerificationStatus pathVerificationStatus,
            SanitizerStatus sanitizerStatus,
            DiagnosticCorrelation diagnosticCorrelation,
            ExecutableTestResult execution,
            Duration executionTime) {

        public TargetResult {
            targetId = requireText(targetId, "execution target id");
            Objects.requireNonNull(target, "execution target");
            Objects.requireNonNull(preparation, "source target preparation result");
            Objects.requireNonNull(status, "source target execution status");
            Objects.requireNonNull(compilationStatus, "compilation status");
            Objects.requireNonNull(runStatus, "run status");
            Objects.requireNonNull(targetReachStatus, "target reach status");
            Objects.requireNonNull(pathVerificationStatus, "path verification status");
            Objects.requireNonNull(sanitizerStatus, "sanitizer status");
            Objects.requireNonNull(diagnosticCorrelation, "diagnostic correlation");
            Objects.requireNonNull(executionTime, "source target execution time");
            if (!target.equals(preparation.target())) {
                throw new IllegalArgumentException(
                        "execution target does not match its preparation result");
            }
            if (executionTime.isNegative()) {
                throw new IllegalArgumentException("source target execution time must not be negative");
            }
            if ((status == Status.SKIPPED) != (execution == null)) {
                throw new IllegalArgumentException(
                        "only skipped targets may omit an executable-stage result");
            }
            if (status == Status.SKIPPED
                    && (compilationStatus != CompilationStatus.NOT_ATTEMPTED
                            || runStatus != RunStatus.NOT_ATTEMPTED
                            || targetReachStatus != TargetReachStatus.NOT_ATTEMPTED
                            || pathVerificationStatus != PathVerificationStatus.NOT_ATTEMPTED
                            || sanitizerStatus != SanitizerStatus.NOT_ATTEMPTED
                            || diagnosticCorrelation != DiagnosticCorrelation.NOT_ATTEMPTED
                            || !executionTime.isZero())) {
                throw new IllegalArgumentException(
                        "skipped targets must not contain execution observations");
            }
        }

        public SourceTargetBatchResult.Status preparationStatus() {
            return preparation.status();
        }

        public int generatedObjectCount() {
            return preparation.generatedStructureSize() == null
                    ? 0
                    : preparation.generatedStructureSize().objectCount();
        }

        public Duration processingTime() {
            return preparation.processingTime().plus(executionTime);
        }

        public String diagnostic() {
            return execution == null ? preparation.diagnostic() : execution.diagnostic();
        }
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.strip();
    }
}
