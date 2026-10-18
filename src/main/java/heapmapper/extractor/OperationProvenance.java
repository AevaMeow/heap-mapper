package heapmapper.extractor;

import heapmapper.cpg.SourceLocation;

import java.util.List;
import java.util.Objects;

/**
 * Explains one normalized operation. CPG node IDs are run-local references;
 * source location is the persistent diagnostic anchor.
 */
public record OperationProvenance(
        int operationIndex,
        OperationPhase phase,
        SourceLocation location,
        String function,
        List<String> cpgNodeIds,
        String code,
        String explanation) {

    public OperationProvenance {
        if (operationIndex < 0) {
            throw new IllegalArgumentException("operation index must not be negative");
        }
        Objects.requireNonNull(phase, "operation phase");
        Objects.requireNonNull(location, "operation source location");
        requireText(function, "operation function");
        Objects.requireNonNull(cpgNodeIds, "operation CPG node ids");
        cpgNodeIds = List.copyOf(cpgNodeIds);
        if (cpgNodeIds.isEmpty()) {
            throw new IllegalArgumentException("operation must reference at least one CPG node");
        }
        for (String nodeId : cpgNodeIds) {
            requireText(nodeId, "operation CPG node id");
        }
        Objects.requireNonNull(code, "operation source code");
        requireText(explanation, "operation explanation");
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
