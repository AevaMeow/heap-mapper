package heapmapper.extractor;

import heapmapper.cpg.SourceLocation;

import java.util.List;
import java.util.Objects;

/** Source identity retained before CPG instructions are translated to mapper IR. */
public record CpgPathProvenance(
        String function,
        SourceLocation location,
        List<String> cpgNodeIds,
        String diagnosticCode) {

    public CpgPathProvenance {
        requireText(function, "provenance function");
        Objects.requireNonNull(location, "provenance location");
        cpgNodeIds = List.copyOf(Objects.requireNonNull(cpgNodeIds, "provenance node ids"));
        if (cpgNodeIds.isEmpty()) {
            throw new IllegalArgumentException("provenance requires at least one CPG node id");
        }
        cpgNodeIds.forEach(id -> requireText(id, "provenance node id"));
        Objects.requireNonNull(diagnosticCode, "provenance diagnostic code");
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
    }
}
