package heapmapper.frontend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.SourceDigest;
import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.CpgSliceJsonReader;
import heapmapper.cpg.DeclarationFacts;
import heapmapper.cpg.OperationCandidate;
import heapmapper.cpg.OperationCandidateCatalog;
import heapmapper.cpg.OperationCandidateCatalogJsonReader;
import heapmapper.cpg.OperationFlowGraph;
import heapmapper.cpg.OperationFlowGraphJsonReader;
import heapmapper.cpg.SourceLocation;
import heapmapper.cpg.TargetPoint;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static heapmapper.frontend.JoernSessionMetrics.ExportKind;
import static heapmapper.frontend.JoernSessionMetrics.Outcome;

/** Owns one temporary CPG and exports independent results from it. */
public final class JoernSourceSession implements AutoCloseable {

    private static final String EXPORTER_RESOURCE =
            "/heapmapper/frontend/export-cpg-slice.sc";
    private static final String DISCOVERY_RESOURCE =
            "/heapmapper/frontend/discover-operation-candidates.sc";
    private static final String OPERATION_FLOW_RESOURCE =
            "/heapmapper/frontend/export-operation-flow.sc";
    private static final int MAX_ERROR_OUTPUT = 8_000;

    private final Path joern;
    private final Duration timeout;
    private final Path workspace;
    private final Path cpg;
    private final Path cpgRoot;
    private final Path sliceExporter;
    private final Path discoveryExporter;
    private final Path operationFlowExporter;
    private final List<Path> sources;
    private final SourceLanguage language;
    private final Cxx17EligibilityValidator cxx17EligibilityValidator;
    private final Map<Path, Path> cpgSources;
    private final Map<Path, String> sourceDigests;
    private final Map<Path, EligibilityLoad> cxx17Eligibility = new HashMap<>();
    private final Map<Path, DeclarationFacts> declarationFacts = new HashMap<>();
    private final DeclarationReader declarationReader;
    private final Duration cpgBuildTime;
    private final List<JoernSessionMetrics.ExportTiming> exportTimings = new ArrayList<>();

    private long exportSequence;
    private boolean closed;
    private boolean stale;

    static JoernSourceSession open(
            List<Path> requestedSources,
            SourceLanguage language,
            Path joernParse,
            Path joern,
            Duration timeout,
            Cxx17EligibilityValidator cxx17EligibilityValidator,
            DeclarationReader declarationReader) throws IOException {
        List<Path> sources = normalizeSources(requestedSources);
        SourceLanguage sessionLanguage = Objects.requireNonNull(language, "source language");
        Path workspace = Files.createTempDirectory("heap-mapper-joern-session-");
        try {
            Path sliceExporter = workspace.resolve("export-cpg-slice.sc");
            Path discoveryExporter = workspace.resolve("discover-operation-candidates.sc");
            Path operationFlowExporter = workspace.resolve("export-operation-flow.sc");
            copyResource(EXPORTER_RESOURCE, sliceExporter);
            copyResource(DISCOVERY_RESOURCE, discoveryExporter);
            copyResource(OPERATION_FLOW_RESOURCE, operationFlowExporter);

            Map<Path, String> digests = digestSources(sources);
            InputLayout input = prepareInput(workspace, sources);
            Path cpg = workspace.resolve("cpg.bin");
            long started = System.nanoTime();
            runProcess(
                    "joern-parse",
                    joernParse,
                    List.of(
                            input.root().toString(),
                            "--output", cpg.toString(),
                            "--language", "c"),
                    workspace,
                    workspace.resolve("joern-parse.log"),
                    timeout);
            Duration buildTime = Duration.ofNanos(System.nanoTime() - started);
            if (!digests.equals(digestSources(sources))) {
                throw new IOException("source files changed while Joern was building the CPG");
            }
            return new JoernSourceSession(
                    joern,
                    timeout,
                    workspace,
                    cpg,
                    input.root(),
                    sliceExporter,
                    discoveryExporter,
                    operationFlowExporter,
                    sources,
                    sessionLanguage,
                    cxx17EligibilityValidator,
                    declarationReader,
                    input.cpgSources(),
                    digests,
                    buildTime);
        } catch (IOException | RuntimeException error) {
            try {
                deleteRecursively(workspace);
            } catch (IOException cleanup) {
                error.addSuppressed(cleanup);
            }
            throw error;
        }
    }

    private JoernSourceSession(
            Path joern,
            Duration timeout,
            Path workspace,
            Path cpg,
            Path cpgRoot,
            Path sliceExporter,
            Path discoveryExporter,
            Path operationFlowExporter,
            List<Path> sources,
            SourceLanguage language,
            Cxx17EligibilityValidator cxx17EligibilityValidator,
            DeclarationReader declarationReader,
            Map<Path, Path> cpgSources,
            Map<Path, String> sourceDigests,
            Duration cpgBuildTime) {
        this.joern = joern;
        this.timeout = timeout;
        this.workspace = workspace;
        this.cpg = cpg;
        this.cpgRoot = cpgRoot;
        this.sliceExporter = sliceExporter;
        this.discoveryExporter = discoveryExporter;
        this.operationFlowExporter = operationFlowExporter;
        this.sources = sources;
        this.language = language;
        this.cxx17EligibilityValidator = Objects.requireNonNull(
                cxx17EligibilityValidator, "C++17 eligibility validator");
        this.declarationReader = Objects.requireNonNull(
                declarationReader, "declaration reader");
        this.cpgSources = cpgSources;
        this.sourceDigests = sourceDigests;
        this.cpgBuildTime = cpgBuildTime;
    }

    public List<Path> sources() {
        return sources;
    }

    public SourceLanguage language() {
        return language;
    }

    /** Digest captured and checked when this CPG was built, not a later file read. */
    public String sourceDigest(Path source) {
        return sourceDigests.get(requireSessionSource(source));
    }

    public synchronized OperationCandidateCatalog discover() throws IOException {
        ensureCurrent();
        var candidates = new ArrayList<OperationCandidate>();
        for (Path source : sources) {
            candidates.addAll(discover(source).candidates());
        }
        return new OperationCandidateCatalog(
                OperationCandidateCatalog.CURRENT_SCHEMA_VERSION, candidates);
    }

    public synchronized OperationCandidateCatalog discover(Path requestedSource)
            throws IOException {
        Path source = requireSessionSource(requestedSource);
        return export(source, ExportKind.DISCOVERY, "operation-catalog", output -> {
            runExporter(
                    "joern discovery",
                    discoveryExporter,
                    source,
                    output,
                    List.of());
            OperationCandidateCatalog catalog = OperationCandidateCatalogJsonReader.read(output);
            for (OperationCandidate candidate : catalog.candidates()) {
                if (!sameSource(candidate.target().location().file(), source)) {
                    throw new IOException(
                            "Joern operation catalog contains a different source: "
                                    + candidate.target().location().file());
                }
            }
            return catalog;
        });
    }

    public synchronized OperationFlowGraph inspect(String function) throws IOException {
        if (sources.size() != 1) {
            throw new IllegalStateException(
                    "inspect(function) requires a single-source Joern session");
        }
        return inspect(sources.getFirst(), function);
    }

    public synchronized OperationFlowGraph inspect(Path requestedSource, String function)
            throws IOException {
        Path source = requireSessionSource(requestedSource);
        String method = requireText(function, "operation flow function");
        return export(source, ExportKind.OPERATION_FLOW, "operation-flow", output -> {
            runExporter(
                    "joern operation flow",
                    operationFlowExporter,
                    source,
                    output,
                    List.of("--param", "functionName=" + method));
            OperationFlowGraph graph = OperationFlowGraphJsonReader.read(output);
            if (!sameSource(graph.sourceFile(), source)) {
                throw new IOException(
                        "Joern operation flow source does not match the request: "
                                + graph.sourceFile());
            }
            if (!graph.method().name().equals(method)) {
                throw new IOException(
                        "Joern operation flow method does not match the request: "
                                + graph.method().name());
            }
            return graph;
        });
    }

    public synchronized SourceAnalysisResult analyze(TargetPoint target) throws IOException {
        Objects.requireNonNull(target, "source analysis target");
        Path source = sourceFor(target);
        return analyze(source, target);
    }

    public synchronized SourceAnalysisResult analyze(
            Path requestedSource, TargetPoint target) throws IOException {
        Path source = requireSessionSource(requestedSource);
        Objects.requireNonNull(target, "source analysis target");
        TargetPoint canonicalTarget = new TargetPoint(
                target.function(),
                new SourceLocation(
                        source.toString(),
                        target.location().line(),
                        target.location().column()));
        if (language == SourceLanguage.CXX17) {
            ensureCurrent();
            Cxx17EligibilityValidator.Result eligibility =
                    cxx17Eligibility(source).target(canonicalTarget.function());
            ensureCurrent();
            if (eligibility instanceof Cxx17EligibilityValidator.Unsupported unsupported) {
                return new SourceAnalysisResult.Unsupported(
                        unsupported.reasonCode(), unsupported.diagnostic());
            }
        }
        try {
            return export(source, ExportKind.TARGET_SLICE, "slice", output -> {
                runExporter(
                        "joern export",
                        sliceExporter,
                        source,
                        output,
                        List.of(
                                "--param", "functionName=" + canonicalTarget.function(),
                                "--param", "targetLine=" + canonicalTarget.location().line(),
                                "--param", "targetColumn="
                                        + (canonicalTarget.location().column() == null
                                                ? 0
                                                : canonicalTarget.location().column()),
                                "--param", "reasonFile=" + reasonFileFor(output)));
                CpgSlice slice = CpgSliceJsonReader.read(output);
                if (!targetMatches(canonicalTarget, slice.target().point())) {
                    throw new IOException(
                            "Joern CPG slice target does not match the request: "
                                    + slice.target().point());
                }
                return new SourceAnalysisResult.Success(slice);
            });
        } catch (ExportRefusedException refused) {
            return new SourceAnalysisResult.Unsupported(refused.reasonCode(), refused.getMessage());
        }
    }

    public synchronized JoernSliceBatchResult analyzeAll(List<TargetPoint> requestedTargets) {
        Objects.requireNonNull(requestedTargets, "batch slice targets");
        var targets = new ArrayList<>(new java.util.LinkedHashSet<>(requestedTargets));
        targets.forEach(target -> Objects.requireNonNull(target, "batch slice target"));
        targets.sort(Comparator
                .comparing((TargetPoint target) -> target.location().file())
                .thenComparing(TargetPoint::function)
                .thenComparingInt(target -> target.location().line())
                .thenComparingInt(target -> target.location().column() == null
                        ? Integer.MAX_VALUE
                        : target.location().column()));

        var entries = new ArrayList<JoernSliceBatchResult.Entry>();
        for (TargetPoint target : targets) {
            try {
                SourceAnalysisResult result = analyze(target);
                if (result instanceof SourceAnalysisResult.Success success) {
                    entries.add(new JoernSliceBatchResult.Success(target, success.slice()));
                } else {
                    var unsupported = (SourceAnalysisResult.Unsupported) result;
                    entries.add(new JoernSliceBatchResult.Failure(
                            target,
                            JoernSliceBatchResult.FailureKind.UNSUPPORTED,
                            unsupported.reasonCode(),
                            unsupported.reason()));
                }
            } catch (IOException error) {
                entries.add(new JoernSliceBatchResult.Failure(
                        target, "EXPORT_FAILED", diagnostic(error)));
            } catch (RuntimeException error) {
                entries.add(new JoernSliceBatchResult.Failure(
                        target, "INVALID_TARGET", diagnostic(error)));
            }
        }
        return new JoernSliceBatchResult(entries);
    }

    public synchronized JoernSessionMetrics metrics() {
        return new JoernSessionMetrics(cpgBuildTime, exportTimings);
    }

    /** Declaration facts of one session source, read once per source while the file is unchanged. */
    public synchronized DeclarationFacts declarationFacts(Path requestedSource) throws IOException {
        Path source = requireSessionSource(requestedSource);
        if (language != SourceLanguage.C) {
            return DeclarationFacts.NONE;
        }
        ensureCurrent();
        DeclarationFacts facts = declarationFacts.get(source);
        if (facts == null) {
            facts = declarationReader.read(source);
            ensureCurrent();
            declarationFacts.put(source, facts);
        }
        return facts;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    Path workspace() {
        return workspace;
    }

    Path cpg() {
        return cpg;
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        if (!Files.exists(workspace)) return;
        deleteRecursively(workspace);
    }

    private <T> T export(
            Path source,
            ExportKind kind,
            String outputName,
            ExportAction<T> action) throws IOException {
        ensureCurrent();
        long sequence = ++exportSequence;
        Path output = workspace.resolve(String.format("%06d-%s.json", sequence, outputName));
        long started = System.nanoTime();
        Outcome outcome = Outcome.FAILURE;
        try {
            T result = action.run(output);
            ensureCurrent();
            outcome = Outcome.SUCCESS;
            return result;
        } catch (IllegalArgumentException error) {
            throw new IOException("Joern emitted invalid " + outputName + " JSON", error);
        } finally {
            exportTimings.add(new JoernSessionMetrics.ExportTiming(
                    sequence,
                    kind,
                    source,
                    Duration.ofNanos(System.nanoTime() - started),
                    outcome));
        }
    }

    /** Reason codes of the slice exporter that the session reports as an unsupported target, not as a technical failure. */
    private static final Set<String> EXPORT_REFUSALS = Set.of("AMBIGUOUS_TARGET");
    private static final Pattern REASON_CODE = Pattern.compile("[A-Z][A-Z0-9_]*");

    static Path reasonFileFor(Path output) {
        return output.resolveSibling(output.getFileName().toString().replaceFirst("\\.json$", "-reason.json"));
    }

    /** Reads the typed refusal the exporter wrote next to its output; anything unexpected stays a technical failure. */
    static ExportRefusedException readRefusal(Path reasonFile) {
        if (!Files.isRegularFile(reasonFile)) return null;
        try {
            JsonNode root = new ObjectMapper().readTree(reasonFile.toFile());
            JsonNode reason = root.path("reason");
            JsonNode message = root.path("message");
            if (!reason.isTextual() || !message.isTextual()
                    || !REASON_CODE.matcher(reason.textValue()).matches()
                    || message.textValue().isBlank()
                    || !EXPORT_REFUSALS.contains(reason.textValue())) {
                return null;
            }
            return new ExportRefusedException(reason.textValue(), message.textValue());
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    /** The exporter reported a known, typed reason for refusing the request. */
    static final class ExportRefusedException extends IOException {
        private final String reasonCode;

        ExportRefusedException(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode;
        }

        String reasonCode() {
            return reasonCode;
        }
    }

    private void runExporter(
            String stage,
            Path script,
            Path source,
            Path output,
            List<String> extraArguments) throws IOException {
        var arguments = new ArrayList<String>();
        arguments.add(cpg.toString());
        arguments.add("--nocolors");
        arguments.add("--script");
        arguments.add(script.toString());
        arguments.addAll(extraArguments);
        arguments.add("--param");
        arguments.add("sourceFile=" + source);
        arguments.add("--param");
        arguments.add("cpgSourceFile=" + cpgSources.get(source));
        arguments.add("--param");
        arguments.add("cpgRoot=" + cpgRoot);
        arguments.add("--param");
        arguments.add("outputFile=" + output);
        Path log = workspace.resolve(String.format("%06d-%s.log", exportSequence,
                stage.replace(' ', '-')));
        try {
            runProcess(stage, joern, arguments, workspace, log, timeout);
        } catch (IOException failure) {
            ExportRefusedException refused = readRefusal(reasonFileFor(output));
            if (refused != null) throw refused;
            throw failure;
        }
    }

    private void ensureCurrent() throws IOException {
        if (closed) throw new IllegalStateException("Joern source session is closed");
        if (stale) throw new IOException("Joern source session is stale");
        if (!sourceDigests.equals(digestSources(sources))) {
            stale = true;
            throw new IOException("source files changed after the CPG was built");
        }
    }

    private Path sourceFor(TargetPoint target) {
        List<Path> matches = sources.stream()
                .filter(source -> sameSource(target.location().file(), source))
                .toList();
        if (matches.size() != 1) {
            throw new IllegalArgumentException(
                    "target source does not identify one session source: "
                            + target.location().file());
        }
        return matches.getFirst();
    }

    private Path requireSessionSource(Path requestedSource) {
        Path source = Objects.requireNonNull(requestedSource, "session source")
                .toAbsolutePath().normalize();
        if (!cpgSources.containsKey(source)) {
            throw new IllegalArgumentException("source is not part of the Joern session: " + source);
        }
        return source;
    }

    private static boolean sameSource(String locationFile, Path source) {
        try {
            return Path.of(locationFile).toAbsolutePath().normalize().equals(source);
        } catch (RuntimeException error) {
            return false;
        }
    }

    private Cxx17EligibilityValidator.TranslationUnit cxx17Eligibility(Path source)
            throws IOException {
        EligibilityLoad load = cxx17Eligibility.get(source);
        if (load == null) {
            try {
                load = new EligibilityLoad(cxx17EligibilityValidator.validate(source), null);
            } catch (IOException error) {
                load = new EligibilityLoad(null, error);
            }
            cxx17Eligibility.put(source, load);
        }
        if (load.failure() != null) {
            throw new IOException(load.failure().getMessage(), load.failure());
        }
        return load.translationUnit();
    }

    private static List<Path> normalizeSources(List<Path> requestedSources) throws IOException {
        Objects.requireNonNull(requestedSources, "Joern session sources");
        if (requestedSources.isEmpty()) {
            throw new IllegalArgumentException("Joern source session requires at least one source");
        }
        var unique = new LinkedHashMap<Path, Path>();
        for (Path requested : requestedSources) {
            Path source = Objects.requireNonNull(requested, "Joern session source")
                    .toAbsolutePath().normalize();
            if (!Files.isRegularFile(source)) {
                throw new IOException("source file does not exist: " + source);
            }
            unique.putIfAbsent(source, source);
        }
        var result = new ArrayList<>(unique.values());
        result.sort(Comparator.comparing(Path::toString));
        return List.copyOf(result);
    }

    private static InputLayout prepareInput(Path workspace, List<Path> sources) throws IOException {
        if (sources.size() == 1) {
            return new InputLayout(sources.getFirst(), Map.of(sources.getFirst(), sources.getFirst()));
        }
        Path input = workspace.resolve("input");
        Files.createDirectory(input);
        var names = new HashMap<String, Path>();
        var mapping = new LinkedHashMap<Path, Path>();
        for (Path source : sources) {
            String name = source.getFileName().toString();
            Path previous = names.putIfAbsent(name, source);
            if (previous != null) {
                throw new IllegalArgumentException(
                        "multi-source Joern session requires unique file names: " + name);
            }
            Path copy = input.resolve(name);
            Files.copy(source, copy);
            mapping.put(source, copy);
        }
        return new InputLayout(input, Map.copyOf(mapping));
    }

    private static Map<Path, String> digestSources(List<Path> sources) throws IOException {
        var result = new LinkedHashMap<Path, String>();
        for (Path source : sources) result.put(source, SourceDigest.sha256(source));
        return Map.copyOf(result);
    }

    private static void copyResource(String resource, Path destination) throws IOException {
        try (InputStream input = JoernSourceSession.class.getResourceAsStream(resource)) {
            if (input == null) throw new IOException("missing Joern script resource: " + resource);
            Files.copy(input, destination);
        }
    }

    private static void runProcess(
            String stage,
            Path executable,
            List<String> arguments,
            Path workspace,
            Path log,
            Duration timeout) throws IOException {
        var command = new ArrayList<String>(arguments.size() + 1);
        command.add(executable.toString());
        command.addAll(arguments);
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
            terminate(process);
            Thread.currentThread().interrupt();
            throw new IOException(stage + " was interrupted", error);
        }
        if (!finished) {
            terminate(process);
            throw new IOException(stage + " timed out after " + timeout);
        }
        if (process.exitValue() != 0) {
            throw new IOException(stage + " failed with exit code " + process.exitValue() + ": "
                    + readLog(log));
        }
    }

    private static void terminate(Process process) {
        process.destroyForcibly();
        for (int attempt = 0; attempt < 3; attempt++) {
            process.descendants()
                    .filter(ProcessHandle::isAlive)
                    .forEach(ProcessHandle::destroyForcibly);
            try {
                if (process.waitFor(1, TimeUnit.SECONDS)
                        && process.descendants().noneMatch(ProcessHandle::isAlive)) return;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static String readLog(Path log) throws IOException {
        String output = Files.readString(log, StandardCharsets.UTF_8).strip();
        if (output.length() <= MAX_ERROR_OUTPUT) return output;
        return output.substring(output.length() - MAX_ERROR_OUTPUT);
    }

    private static void deleteRecursively(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) return;
        IOException failure = null;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException error) {
                    if (failure == null) failure = error;
                    else failure.addSuppressed(error);
                }
            }
        }
        if (failure != null) throw failure;
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.strip();
    }

    private static String diagnostic(Exception error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName()
                : message;
    }

    static boolean targetMatches(TargetPoint requested, TargetPoint actual) {
        return requested.function().equals(actual.function())
                && sameSource(actual.location().file(), Path.of(requested.location().file())
                        .toAbsolutePath().normalize())
                && requested.location().line() == actual.location().line()
                && (requested.location().column() == null
                        || requested.location().column().equals(actual.location().column()));
    }

    @FunctionalInterface
    private interface ExportAction<T> {
        T run(Path output) throws IOException;
    }

    private record InputLayout(Path root, Map<Path, Path> cpgSources) {}

    private record EligibilityLoad(
            Cxx17EligibilityValidator.TranslationUnit translationUnit,
            IOException failure) {}
}
