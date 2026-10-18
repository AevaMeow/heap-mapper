package heapmapper.extractor;

import heapmapper.model.PathDocument;
import heapmapper.model.PathOperation;

import java.util.List;
import java.util.Objects;

/**
 * A normalized selected path with one provenance entry per operation.
 *
 * <p>The operations form analysis IR, not a sequence that the harness must
 * execute before calling the target. Consumers must honor each provenance
 * phase when separating initial-state requirements from target runtime effects.
 */
public record ExtractedPath(
        PathDocument document,
        List<OperationProvenance> provenance) {

    public ExtractedPath {
        Objects.requireNonNull(document, "path document");
        Objects.requireNonNull(provenance, "operation provenance");
        provenance = List.copyOf(provenance);
        if (document.operations().size() != provenance.size()) {
            throw new IllegalArgumentException(
                    "operation provenance count must match path operation count");
        }
        for (int index = 0; index < provenance.size(); index++) {
            OperationProvenance origin = provenance.get(index);
            if (origin.operationIndex() != index) {
                throw new IllegalArgumentException(
                        "operation provenance index "
                                + origin.operationIndex()
                                + " does not match position " + index);
            }
            PathOperation operation = document.operations().get(index);
            if (origin.phase() == OperationPhase.INITIAL_STATE_CONSTRAINT
                    && !(operation instanceof PathOperation.Constraint)) {
                throw new IllegalArgumentException(
                        "initial-state operation must be a constraint at index " + index);
            }
        }
    }
}
