package heapmapper.cpg;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** A versioned, frontend-neutral catalog of selectable source operations. */
public record OperationCandidateCatalog(
        int schemaVersion,
        List<OperationCandidate> candidates) {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    public OperationCandidateCatalog {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "unsupported operation catalog schema_version: " + schemaVersion);
        }
        Objects.requireNonNull(candidates, "operation candidates");

        var ordered = new ArrayList<>(List.copyOf(candidates));
        ordered.sort(Comparator
                .comparing((OperationCandidate candidate) ->
                        candidate.target().location().file())
                .thenComparing(candidate -> candidate.target().function())
                .thenComparingInt(candidate -> candidate.target().location().line())
                .thenComparingInt(candidate -> candidate.target().location().column())
                .thenComparing(OperationCandidate::kind)
                .thenComparing(OperationCandidate::code));
        candidates = List.copyOf(ordered);

        var targets = new HashSet<TargetPoint>();
        for (OperationCandidate candidate : candidates) {
            if (!targets.add(candidate.target())) {
                throw new IllegalArgumentException(
                        "duplicate operation candidate target: " + candidate.target());
            }
        }
    }
}
