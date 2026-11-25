package heapmapper.frontend;

import java.nio.file.Path;
import java.util.Objects;

public record OperationFlowRequest(Path source, String function) {

    public OperationFlowRequest {
        Objects.requireNonNull(source, "source path");
        source = source.toAbsolutePath().normalize();
        Objects.requireNonNull(function, "function name");
        if (function.isBlank()) throw new IllegalArgumentException("function name must not be blank");
        function = function.strip();
    }
}
