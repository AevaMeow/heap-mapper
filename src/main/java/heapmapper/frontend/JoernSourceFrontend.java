package heapmapper.frontend;

import heapmapper.cpg.OperationCandidateCatalog;
import heapmapper.cpg.OperationFlowGraph;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Opens temporary Joern sessions and preserves the legacy one-request API. */
public final class JoernSourceFrontend
        implements SourceFrontend, OperationCatalogFrontend, OperationFlowFrontend {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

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

    public JoernSourceSession openSession(Path source) throws IOException {
        return openSession(List.of(source));
    }

    public JoernSourceSession openSession(List<Path> sources) throws IOException {
        return JoernSourceSession.open(sources, joernParse, joern, timeout);
    }

    @Override
    public SourceAnalysisResult analyze(SourceAnalysisRequest request) throws IOException {
        Objects.requireNonNull(request, "source analysis request");
        try (var session = openSession(request.source())) {
            return session.analyze(request.source(), request.target());
        }
    }

    @Override
    public OperationCandidateCatalog discover(OperationCatalogRequest request) throws IOException {
        Objects.requireNonNull(request, "operation catalog request");
        try (var session = openSession(request.source())) {
            return session.discover(request.source());
        }
    }

    @Override
    public OperationFlowGraph inspect(OperationFlowRequest request) throws IOException {
        Objects.requireNonNull(request, "operation flow request");
        try (var session = openSession(request.source())) {
            return session.inspect(request.source(), request.function());
        }
    }

    private static Path normalize(Path path, String label) {
        return Objects.requireNonNull(path, label).toAbsolutePath().normalize();
    }
}
