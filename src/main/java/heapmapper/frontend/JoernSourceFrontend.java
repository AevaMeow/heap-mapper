package heapmapper.frontend;

import heapmapper.cpg.CpgSliceJsonReader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Runs Joern out of process and imports its versioned, frontend-neutral slice. */
public final class JoernSourceFrontend implements SourceFrontend {

    private static final String EXPORTER_RESOURCE =
            "/heapmapper/frontend/export-cpg-slice.sc";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);
    private static final int MAX_ERROR_OUTPUT = 8_000;

    private final Path joernParse;
    private final Path joern;
    private final Duration timeout;

    public JoernSourceFrontend(Path joernCliDirectory) {
        this(
                Objects.requireNonNull(joernCliDirectory, "Joern CLI directory")
                        .resolve("joern-parse"),
                joernCliDirectory.resolve("joern"),
                DEFAULT_TIMEOUT);
    }

    public JoernSourceFrontend(Path joernParse, Path joern, Duration timeout) {
        this.joernParse = normalize(joernParse, "joern-parse executable");
        this.joern = normalize(joern, "joern executable");
        this.timeout = Objects.requireNonNull(timeout, "Joern process timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Joern process timeout must be positive");
        }
    }

    @Override
    public SourceAnalysisResult analyze(SourceAnalysisRequest request) throws IOException {
        Objects.requireNonNull(request, "source analysis request");
        if (!Files.isRegularFile(request.source())) {
            throw new IOException("source file does not exist: " + request.source());
        }

        Path workspace = Files.createTempDirectory("heap-mapper-joern-");
        try {
            Path cpg = workspace.resolve("cpg.bin");
            Path exporter = workspace.resolve("export-cpg-slice.sc");
            Path slice = workspace.resolve("slice.json");
            copyExporter(exporter);

            run(
                    "joern-parse",
                    joernParse,
                    List.of(
                            request.source().toString(),
                            "--output", cpg.toString(),
                            "--language", "c"),
                    workspace);

            var target = request.target();
            run(
                    "joern export",
                    joern,
                    List.of(
                            cpg.toString(),
                            "--nocolors",
                            "--script", exporter.toString(),
                            "--param", "functionName=" + target.function(),
                            "--param", "sourceFile=" + request.source(),
                            "--param", "targetLine=" + target.location().line(),
                            "--param", "targetColumn="
                                    + (target.location().column() == null
                                            ? 0
                                            : target.location().column()),
                            "--param", "outputFile=" + slice),
                    workspace);

            try {
                return new SourceAnalysisResult.Success(CpgSliceJsonReader.read(slice));
            } catch (IllegalArgumentException error) {
                throw new IOException("Joern emitted an invalid CPG slice", error);
            }
        } finally {
            deleteRecursively(workspace);
        }
    }

    private void run(String stage, Path executable, List<String> arguments, Path workspace)
            throws IOException {
        var command = new ArrayList<String>(arguments.size() + 1);
        command.add(executable.toString());
        command.addAll(arguments);

        Path log = workspace.resolve(stage.replace(' ', '-') + ".log");
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
        } catch (IOException error) {
            throw new IOException("failed to start " + stage + ": " + executable, error);
        }

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException(stage + " was interrupted", error);
        }
        if (!finished) {
            process.destroyForcibly();
            throw new IOException(stage + " timed out after " + timeout);
        }
        if (process.exitValue() != 0) {
            throw new IOException(
                    stage + " failed with exit code " + process.exitValue() + ": "
                            + readLog(log));
        }
    }

    private static void copyExporter(Path destination) throws IOException {
        try (InputStream input = JoernSourceFrontend.class.getResourceAsStream(EXPORTER_RESOURCE)) {
            if (input == null) {
                throw new IOException("missing Joern exporter resource: " + EXPORTER_RESOURCE);
            }
            Files.copy(input, destination);
        }
    }

    private static String readLog(Path log) throws IOException {
        String output = Files.readString(log, StandardCharsets.UTF_8).strip();
        if (output.length() <= MAX_ERROR_OUTPUT) return output;
        return output.substring(output.length() - MAX_ERROR_OUTPUT);
    }

    private static Path normalize(Path path, String label) {
        return Objects.requireNonNull(path, label).toAbsolutePath().normalize();
    }

    private static void deleteRecursively(Path directory) {
        if (directory == null || !Files.exists(directory)) return;
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Temporary Joern output must not mask the analysis result.
                }
            });
        } catch (IOException ignored) {
            // Temporary Joern output must not mask the analysis result.
        }
    }
}
