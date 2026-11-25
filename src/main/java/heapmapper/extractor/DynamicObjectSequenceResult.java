package heapmapper.extractor;

import heapmapper.cpg.OperationFlowGraph;
import heapmapper.cpg.TargetPoint;

import java.util.List;
import java.util.Objects;

/** One CFG-ordered relationship between operations on the same abstract pointer value. */
public record DynamicObjectSequenceResult(
        Sequence sequence,
        Outcome outcome,
        Status status,
        OperationFlowGraph.Operation first,
        OperationFlowGraph.Operation target,
        List<String> sharedDefinitionRoots,
        String reason,
        TargetPoint finalTarget) {

    public enum Sequence {
        FIELD_READ_AFTER_FREE,
        DOUBLE_FREE,
        FIELD_READ_BEFORE_FREE
    }

    public enum Outcome {
        VIOLATION,
        SAFE_CONTROL
    }

    public enum Status {
        CONFIRMED,
        POTENTIAL,
        UNDETERMINED,
        UNSUPPORTED
    }

    public DynamicObjectSequenceResult {
        Objects.requireNonNull(sequence, "dynamic-object sequence");
        Objects.requireNonNull(outcome, "dynamic-object sequence outcome");
        Objects.requireNonNull(status, "dynamic-object sequence status");
        Objects.requireNonNull(first, "dynamic-object sequence first operation");
        Objects.requireNonNull(target, "dynamic-object sequence target operation");
        sharedDefinitionRoots = List.copyOf(
                Objects.requireNonNull(sharedDefinitionRoots, "shared definition roots"));
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("dynamic-object sequence reason must not be blank");
        }
        reason = reason.strip();
        Objects.requireNonNull(finalTarget, "dynamic-object sequence final target");
        if (outcome == Outcome.SAFE_CONTROL && sequence != Sequence.FIELD_READ_BEFORE_FREE) {
            throw new IllegalArgumentException("only read-before-free is a safe control");
        }
        if (outcome == Outcome.VIOLATION && sequence == Sequence.FIELD_READ_BEFORE_FREE) {
            throw new IllegalArgumentException("read-before-free must be a safe control");
        }
    }
}
