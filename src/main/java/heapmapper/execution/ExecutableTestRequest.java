package heapmapper.execution;

import heapmapper.cpg.CpgSlice;
import heapmapper.generator.GeneratedTestData;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

public record ExecutableTestRequest(
        Path source,
        CpgSlice slice,
        GeneratedTestData testData,
        Set<String> releasedInputObjects) {

    public ExecutableTestRequest(
            Path source,
            CpgSlice slice,
            GeneratedTestData testData) {
        this(source, slice, testData, Set.of());
    }

    public ExecutableTestRequest {
        Objects.requireNonNull(source, "source path");
        Objects.requireNonNull(slice, "CPG slice");
        Objects.requireNonNull(testData, "generated test data");
        releasedInputObjects = Set.copyOf(Objects.requireNonNull(
                releasedInputObjects, "released input objects"));
        source = source.toAbsolutePath().normalize();
    }
}
