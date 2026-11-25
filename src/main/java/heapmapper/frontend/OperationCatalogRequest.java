package heapmapper.frontend;

import java.nio.file.Path;
import java.util.Objects;

public record OperationCatalogRequest(Path source) {

    public OperationCatalogRequest {
        Objects.requireNonNull(source, "source path");
        source = source.toAbsolutePath().normalize();
    }
}
