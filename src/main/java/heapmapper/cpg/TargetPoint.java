package heapmapper.cpg;

import java.util.Objects;

public record TargetPoint(String function, SourceLocation location) {

    public TargetPoint {
        Objects.requireNonNull(function, "target function");
        Objects.requireNonNull(location, "target location");
        if (function.isBlank()) {
            throw new IllegalArgumentException("target function must not be blank");
        }
    }
}
