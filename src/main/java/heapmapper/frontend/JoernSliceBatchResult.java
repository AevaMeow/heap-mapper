package heapmapper.frontend;

import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.TargetPoint;

import java.util.List;
import java.util.Objects;

/** Independent target-slice export outcomes from one reused CPG. */
public record JoernSliceBatchResult(List<Entry> entries) {

    public enum FailureKind {
        UNSUPPORTED,
        TECHNICAL_FAILURE
    }

    public JoernSliceBatchResult {
        entries = List.copyOf(Objects.requireNonNull(entries, "batch slice entries"));
    }

    public sealed interface Entry permits Success, Failure {
        TargetPoint target();
    }

    public record Success(TargetPoint target, CpgSlice slice) implements Entry {
        public Success {
            Objects.requireNonNull(target, "batch slice target");
            Objects.requireNonNull(slice, "batch CPG slice");
            if (!JoernSourceSession.targetMatches(target, slice.target().point())) {
                throw new IllegalArgumentException("batch slice target does not match its request");
            }
        }
    }

    public record Failure(
            TargetPoint target,
            FailureKind kind,
            String reasonCode,
            String diagnostic)
            implements Entry {
        public Failure {
            Objects.requireNonNull(target, "failed batch slice target");
            Objects.requireNonNull(kind, "batch slice failure kind");
            reasonCode = requireText(reasonCode, "batch slice failure reason code");
            diagnostic = requireText(diagnostic, "batch slice failure diagnostic");
        }

        public Failure(TargetPoint target, String reasonCode, String diagnostic) {
            this(target, FailureKind.TECHNICAL_FAILURE, reasonCode, diagnostic);
        }
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.strip();
    }
}
