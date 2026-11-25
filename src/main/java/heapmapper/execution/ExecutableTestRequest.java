package heapmapper.execution;

import heapmapper.cpg.CpgSlice;
import heapmapper.generator.GeneratedTestData;

import java.nio.file.Path;
import java.util.Objects;

public record ExecutableTestRequest(
        Path source,
        CpgSlice slice,
        GeneratedTestData testData) {

    public ExecutableTestRequest {
        Objects.requireNonNull(source, "source path");
        Objects.requireNonNull(slice, "CPG slice");
        Objects.requireNonNull(testData, "generated test data");
        source = source.toAbsolutePath().normalize();
    }
}
