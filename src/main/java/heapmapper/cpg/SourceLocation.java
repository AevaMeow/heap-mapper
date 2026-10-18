package heapmapper.cpg;

import java.util.Objects;

public record SourceLocation(String file, int line, Integer column) {

    public SourceLocation {
        Objects.requireNonNull(file, "source file");
        if (file.isBlank()) {
            throw new IllegalArgumentException("source file must not be blank");
        }
        if (line < 1) {
            throw new IllegalArgumentException("source line must be positive");
        }
        if (column != null && column < 1) {
            throw new IllegalArgumentException("source column must be positive");
        }
    }
}
