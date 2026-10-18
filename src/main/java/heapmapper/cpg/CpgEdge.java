package heapmapper.cpg;

import java.util.Objects;

public record CpgEdge(
        String sourceId,
        String targetId,
        Kind kind,
        BranchPolarity branch,
        String symbolId) {

    public enum Kind {
        DATA,
        CONTROL,
        CFG
    }

    public enum BranchPolarity {
        TRUE,
        FALSE,
        NONE,
        UNKNOWN
    }

    public CpgEdge {
        requireText(sourceId, "edge source id");
        requireText(targetId, "edge target id");
        Objects.requireNonNull(kind, "edge kind");
        Objects.requireNonNull(branch, "edge branch polarity");
        if (symbolId != null && symbolId.isBlank()) {
            throw new IllegalArgumentException("edge symbol id must not be blank");
        }
        if (kind == Kind.DATA && branch != BranchPolarity.NONE) {
            throw new IllegalArgumentException("data edge branch polarity must be NONE");
        }
        if (kind == Kind.DATA && symbolId == null) {
            throw new IllegalArgumentException("data edge requires a symbol id");
        }
        if (kind == Kind.CONTROL && branch == BranchPolarity.NONE) {
            throw new IllegalArgumentException(
                    "control edge requires TRUE, FALSE, or UNKNOWN branch polarity");
        }
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
