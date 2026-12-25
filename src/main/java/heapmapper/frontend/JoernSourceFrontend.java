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
    private final Cxx17EligibilityValidator cxx17EligibilityValidator;
    private final DeclarationReader declarationReader;

    public JoernSourceFrontend(Path joernCliDirectory) {
        this(
                Objects.requireNonNull(joernCliDirectory, "Joern CLI directory")
                        .resolve("joern-parse"),
                joernCliDirectory.resolve("joern"),
                DEFAULT_TIMEOUT);
    }

    public JoernSourceFrontend(Path joernParse, Path joern, Duration timeout) {
        this(joernParse, joern, timeout, new ClangCxx17EligibilityValidator());
    }

    public JoernSourceFrontend(
            Path joernParse,
            Path joern,
            Duration timeout,
            Cxx17EligibilityValidator cxx17EligibilityValidator) {
        this(joernParse, joern, timeout, cxx17EligibilityValidator, new ClangDeclarations());
    }

    public JoernSourceFrontend(
            Path joernParse,
            Path joern,
            Duration timeout,
            Cxx17EligibilityValidator cxx17EligibilityValidator,
            DeclarationReader declarationReader) {
        this.joernParse = normalize(joernParse, "joern-parse executable");
        this.joern = normalize(joern, "joern executable");
        this.timeout = Objects.requireNonNull(timeout, "Joern process timeout");
        this.cxx17EligibilityValidator = Objects.requireNonNull(
                cxx17EligibilityValidator, "C++17 eligibility validator");
        this.declarationReader = Objects.requireNonNull(
                declarationReader, "declaration reader");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Joern process timeout must be positive");
        }
    }

    public JoernSourceSession openSession(Path source) throws IOException {
        Path requestedSource = Objects.requireNonNull(source, "Joern session source");
        return openSession(requestedSource, SourceLanguage.detect(requestedSource));
    }

    public JoernSourceSession openSession(Path source, SourceLanguage language) throws IOException {
        Path requestedSource = Objects.requireNonNull(source, "Joern session source");
        SourceLanguage.require(requestedSource, language);
        return JoernSourceSession.open(
                List.of(requestedSource), language, joernParse, joern, timeout,
                cxx17EligibilityValidator, declarationReader);
    }

    public JoernSourceSession openSession(List<Path> sources) throws IOException {
        SourceLanguage language = SourceLanguage.detect(sources);
        return JoernSourceSession.open(
                sources, language, joernParse, joern, timeout,
                cxx17EligibilityValidator, declarationReader);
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
