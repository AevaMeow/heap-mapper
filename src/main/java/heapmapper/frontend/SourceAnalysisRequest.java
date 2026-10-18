package heapmapper.frontend;

import heapmapper.cpg.TargetPoint;

import java.nio.file.Path;
import java.util.Objects;

public record SourceAnalysisRequest(Path source, TargetPoint target) {

    public SourceAnalysisRequest {
        Objects.requireNonNull(source, "source path");
        Objects.requireNonNull(target, "target point");
        source = source.toAbsolutePath().normalize();
    }
}
