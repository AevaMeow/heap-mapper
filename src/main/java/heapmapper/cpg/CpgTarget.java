package heapmapper.cpg;

import java.util.Objects;

public record CpgTarget(TargetPoint point, String nodeId) {

    public CpgTarget {
        Objects.requireNonNull(point, "target point");
        Objects.requireNonNull(nodeId, "target node id");
        if (nodeId.isBlank()) {
            throw new IllegalArgumentException("target node id must not be blank");
        }
    }
}
