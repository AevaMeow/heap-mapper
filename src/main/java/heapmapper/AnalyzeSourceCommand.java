package heapmapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.cpg.DeclarationFacts;
import heapmapper.cpg.OperationCandidate;
import heapmapper.cpg.TargetPoint;
import heapmapper.execution.ControlArtifactExport;
import heapmapper.execution.ExecutableStage;
import heapmapper.frontend.JoernSessionMetrics;
import heapmapper.frontend.JoernSourceFrontend;
import heapmapper.frontend.JoernSourceSession;
import heapmapper.frontend.SourceLanguage;
import heapmapper.model.MappingResult;
import heapmapper.pipeline.SourceTargetBatchOrchestrator;
import heapmapper.pipeline.SourceTargetBatchResult;
import heapmapper.pipeline.SourceTargetBatchResult.Stage;
import heapmapper.pipeline.SourceTargetExecutionOrchestrator;
import heapmapper.pipeline.SourceTargetExecutionResult;
import heapmapper.reachability.ReachabilityAnalyzer;
import heapmapper.reachability.ReachabilityChange;
import heapmapper.reachability.ReachabilityChange.Roots;
import heapmapper.reachability.ReachabilityChangeAnalyzer;

import java.io.IOException;
import java.nio.file.Files;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Routes one source file through discovery and the existing per-target pipeline. */
final class AnalyzeSourceCommand {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_DIAGNOSTIC_LENGTH = 500;

    private AnalyzeSourceCommand() {}

    static int run(String[] args) {
        Options options;
        try {
            options = parse(args);
        } catch (IllegalArgumentException error) {
            System.err.println("heap-mapper: " + error.getMessage());
            return 2;
        }

        long started = System.nanoTime();
        try {
            var frontend = new JoernSourceFrontend(options.joernCli());
            try (var session = frontend.openSession(options.source(), options.language())) {
                var catalog = session.discover();
                var kinds = new LinkedHashMap<TargetPoint, OperationCandidate.Kind>();
                var uniqueTargets = new LinkedHashSet<TargetPoint>();
                for (OperationCandidate candidate : catalog.candidates()) {
                    if (uniqueTargets.add(candidate.target())) {
                        kinds.put(candidate.target(), candidate.kind());
                    }
                }

                List<TargetPoint> targets = List.copyOf(uniqueTargets);
                var slices = session.analyzeAll(targets);
                var preparation = new SourceTargetBatchOrchestrator(session::declarationFacts)
                        .process(slices);
                reportDeclarationFacts(System.err, preparation, session, options.source());
                var export = options.outputDir() == null ? null : new ControlArtifactExport(
                        options.outputDir(), session.sourceDigest(options.source()), targets);
                if (export != null) preparation.entries().forEach(export::recordPreparation);
                var stage = new ExecutableStage();
                SourceTargetExecutionResult execution = options.execute()
                        ? new SourceTargetExecutionOrchestrator(request -> stage.execute(request, export)).process(preparation)
                        : null;

                Map<String, Object> report = report(
                        options,
                        catalog.candidates().size(),
                        kinds,
                        preparation,
                        execution,
                        export,
                        session.language(),
                        session.metrics(),
                        elapsed(started));
                report.put("source_sha256", session.sourceDigest(options.source()));
                report.put("compile_standard", session.language() == SourceLanguage.C ? "c11" : "c++17");
                if (options.outputDir() != null) {
                    try {
                        report.put("report_storage", Map.of("status", "SAVED", "file", "report.json"));
                        saveReport(report, options.outputDir());
                    } catch (IOException error) {
                        report.put("report_storage", Map.of("status", "FAILED", "diagnostic", error.toString()));
                        System.out.println(JSON.writeValueAsString(report));
                        return 1;
                    }
                }
                System.out.println(JSON.writeValueAsString(report));
                return export != null && export.failed() ? 1 : 0;
            }
        } catch (IllegalArgumentException error) {
            System.err.println("heap-mapper: " + compact(error.getMessage()));
            return 2;
        } catch (IOException error) {
            System.err.println("heap-mapper: " + compact(error.getMessage()));
            return 1;
        }
    }

    static void saveReport(Map<String, Object> report, Path directory) throws IOException {
        if (Files.isSymbolicLink(directory)) throw new IOException("output directory is a symbolic link");
        Files.createDirectories(directory);
        Path pending = Files.createTempFile(directory, ".report-", ".tmp");
        try {
            JSON.writeValue(pending.toFile(), report);
            // Publish a complete document and never replace an earlier run (Linux).
            Files.createLink(directory.resolve("report.json"), pending);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static Options parse(String[] args) {
        String source = null;
        String configuredJoern = System.getProperty("heapmapper.joern.cli");
        String joernCli = configuredJoern == null || configuredJoern.isBlank()
                ? null
                : configuredJoern;
        boolean execute = false;
        Path outputDir = null;

        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--joern-cli" -> joernCli = optionValue(args, ++index, "--joern-cli");
                case "--execute" -> execute = true;
                case "--output-dir" -> {
                    if (outputDir != null) throw new IllegalArgumentException("duplicate --output-dir");
                    String value = optionValue(args, ++index, "--output-dir");
                    if (value.isBlank()) throw new IllegalArgumentException("empty --output-dir");
                    outputDir = Path.of(value);
                }
                default -> {
                    if (args[index].startsWith("--")) {
                        throw new IllegalArgumentException("unknown analyze-source option "
                                + args[index]);
                    }
                    if (source != null) {
                        throw new IllegalArgumentException(
                                "analyze-source accepts exactly one source file");
                    }
                    source = args[index];
                }
            }
        }

        if (source == null) {
            throw new IllegalArgumentException("analyze-source requires a C or C++ source file");
        }
        if (joernCli == null) {
            throw new IllegalArgumentException(
                    "analyze-source requires --joern-cli or -Dheapmapper.joern.cli");
        }

        Path sourcePath = Path.of(source).toAbsolutePath().normalize();
        if (!Files.isRegularFile(sourcePath)) {
            throw new IllegalArgumentException("source file does not exist: " + sourcePath);
        }
        SourceLanguage language = SourceLanguage.detect(sourcePath);
        Path joernPath = Path.of(joernCli).toAbsolutePath().normalize();
        if (!Files.isExecutable(joernPath.resolve("joern-parse"))
                || !Files.isExecutable(joernPath.resolve("joern"))) {
            throw new IllegalArgumentException(
                    "Joern CLI directory must contain executable joern-parse and joern: "
                            + joernPath);
        }
        return new Options(sourcePath, language, joernPath, execute, outputDir);
    }

    private static String optionValue(String[] args, int index, String option) {
        if (index >= args.length || args[index].startsWith("--")) {
            throw new IllegalArgumentException("missing value for " + option);
        }
        return args[index];
    }

    private static Map<String, Object> report(
            Options options,
            int discoveredCandidates,
            Map<TargetPoint, OperationCandidate.Kind> kinds,
            SourceTargetBatchResult preparation,
            SourceTargetExecutionResult execution,
            ControlArtifactExport export,
            SourceLanguage language,
            JoernSessionMetrics metrics,
            long totalNanos) {
        var report = new LinkedHashMap<String, Object>();
        report.put("command", "analyze-source");
        report.put("source", options.source().toString());
        report.put("language", language.name());
        report.put("mode", options.execute() ? "GENERATE_AND_EXECUTE" : "GENERATE_ONLY");
        report.put("discovered_candidates", discoveredCandidates);
        report.put("targets", targetReports(kinds, preparation, execution, export));
        report.put("timings", timingReport(metrics, totalNanos));
        return report;
    }

    private static List<Map<String, Object>> targetReports(
            Map<TargetPoint, OperationCandidate.Kind> kinds,
            SourceTargetBatchResult preparation,
            SourceTargetExecutionResult execution, ControlArtifactExport export) {
        var results = new ArrayList<Map<String, Object>>(preparation.entries().size());
        for (int index = 0; index < preparation.entries().size(); index++) {
            SourceTargetBatchResult.TargetResult prepared = preparation.entries().get(index);
            SourceTargetExecutionResult.TargetResult executed = execution == null
                    ? null
                    : execution.entries().get(index);
            var target = new LinkedHashMap<String, Object>();
            target.put("target_id", prepared.target().function() + "@" + prepared.target().location().line()
                    + ":" + prepared.target().location().column());
            target.put("kind", enumName(kinds.get(prepared.target())));
            target.put("function", prepared.target().function());
            target.put("file", prepared.target().location().file());
            target.put("line", prepared.target().location().line());
            target.put("column", prepared.target().location().column());
            target.put("preparation", preparationReport(prepared));
            target.put("execution", executed == null ? null : executionReport(executed));
            if (export != null) target.put("artifacts", export.status(prepared.target()));
            if (prepared.artifacts() != null && prepared.artifacts().mappingResult() != null) {
                target.put("reachability_at_target",
                        reachabilityReport(prepared.artifacts().mappingResult()));
            }
            results.add(target);
        }
        return results;
    }

    private static Map<String, Object> reachabilityReport(MappingResult mapping) {
        var report = new LinkedHashMap<String, Object>();
        report.put("point", ReachabilityChange.TARGET_POINT);
        report.put("moment", ReachabilityChange.TARGET_MOMENT);
        report.put("basis", ReachabilityChange.MAPPER_STATE);
        report.put("entry_root",
                policyReport(ReachabilityChangeAnalyzer.analyse(mapping, Roots.ENTRY_ROOT)));
        report.put("function_state",
                policyReport(ReachabilityChangeAnalyzer.analyse(mapping, Roots.FUNCTION_STATE)));
        return report;
    }

    private static Map<String, Object> policyReport(ReachabilityChange change) {
        var report = new LinkedHashMap<String, Object>();
        report.put("status", change.status().name());
        report.put("roots_before", change.rootsBefore());
        report.put("roots_at_target", change.rootsAtTarget());
        report.put("reachable_before", change.before() == null ? null : change.before().reachable());
        report.put("reachable_at_target", change.atTarget() == null ? null : change.atTarget().reachable());
        report.put("expired_at_target", change.atTarget() == null ? null : change.atTarget().expired());
        report.put("stayed_reachable", change.addresses(change.stayedReachable()));
        report.put("became_unreachable", change.addresses(change.becameUnreachable()));
        report.put("became_reachable", change.addresses(change.becameReachable()));
        report.put("ended_by_deallocation", change.addresses(change.endedByDeallocation()));
        report.put("ended_by_scope_exit", change.addresses(change.endedByScopeExit()));
        report.put("created_on_path", change.addresses(change.createdOnPath()));
        report.put("heap_objects_outside_roots", change.addresses(change.heapObjectsOutsideRoots()));
        report.put("non_heap_objects_outside_roots", change.addresses(change.nonHeapObjectsOutsideRoots()));
        report.put("undetermined", change.addresses(change.undetermined()));
        report.put("undetermined_links", undeterminedLinks(change.atTarget()));
        report.put("missing", change.atTarget() instanceof ReachabilityAnalyzer.Snapshot.Inconclusive inconclusive
                ? inconclusive.missing() : List.of());
        return report;
    }

    private static List<String> undeterminedLinks(ReachabilityAnalyzer.Snapshot snapshot) {
        if (snapshot == null) return List.of();
        return snapshot.undetermined().stream()
                .map(link -> link.address() + "." + link.field() + "/" + link.reason())
                .toList();
    }

    private static Map<String, Object> preparationReport(
            SourceTargetBatchResult.TargetResult result) {
        var report = new LinkedHashMap<String, Object>();
        report.put("status", result.status().name());
        report.put("last_successful_stage", result.lastSuccessfulStage().name());
        report.put("failed_stage", enumName(result.failedStage()));
        report.put("reason_code", result.reasonCode());
        report.put("diagnostic", compact(result.diagnostic()));
        report.put("structure_size", structureSize(result.generatedStructureSize()));
        report.put("processing_nanos", result.processingTime().toNanos());
        return report;
    }

    private static Map<String, Object> executionReport(
            SourceTargetExecutionResult.TargetResult result) {
        var report = new LinkedHashMap<String, Object>();
        report.put("status", result.status().name());
        report.put("compilation", result.compilationStatus().name());
        report.put("run", result.runStatus().name());
        report.put("target_reach", result.targetReachStatus().name());
        report.put("path_verification", result.pathVerificationStatus().name());
        report.put("sanitizer", result.sanitizerStatus().name());
        report.put("diagnostic_correlation", result.diagnosticCorrelation().name());
        var observed = result.execution();
        if (result.compilationStatus() == SourceTargetExecutionResult.CompilationStatus.FAILED && observed != null) {
            report.put("compiler_diagnostic", compact(observed.compilerOutput()));
        }
        report.put("stage_outcome", observed == null ? null : observed.status().name());
        report.put("stage_exit_code", observed == null ? null : observed.exitCode());
        report.put("observed_error_kind", observed == null ? null : enumName(observed.sanitizerViolationKind()));
        report.put("expected_class_match", "NOT_EVALUATED");
        report.put("diagnostic", compact(result.diagnostic()));
        report.put("execution_nanos", result.executionTime().toNanos());
        return report;
    }

    private static Map<String, Object> structureSize(
            SourceTargetBatchResult.GeneratedStructureSize size) {
        if (size == null) return null;
        var report = new LinkedHashMap<String, Object>();
        report.put("objects", size.objectCount());
        report.put("scalar_fields", size.scalarFieldCount());
        report.put("pointer_fields", size.pointerFieldCount());
        return report;
    }

    private static Map<String, Object> timingReport(
            JoernSessionMetrics metrics,
            long totalNanos) {
        var exports = new ArrayList<Map<String, Object>>(metrics.exports().size());
        for (JoernSessionMetrics.ExportTiming timing : metrics.exports()) {
            var export = new LinkedHashMap<String, Object>();
            export.put("sequence", timing.sequence());
            export.put("kind", timing.kind().name());
            export.put("outcome", timing.outcome().name());
            export.put("elapsed_nanos", timing.elapsed().toNanos());
            exports.add(export);
        }
        var report = new LinkedHashMap<String, Object>();
        report.put("cpg_build_nanos", metrics.cpgBuildTime().toNanos());
        report.put("exports", exports);
        report.put("total_nanos", totalNanos);
        return report;
    }

    private static String enumName(Enum<?> value) {
        return value == null ? null : value.name();
    }

    static void reportDeclarationFacts(
            PrintStream err,
            SourceTargetBatchResult preparation,
            JoernSourceSession session,
            Path source) {
        boolean requested = preparation.entries().stream().anyMatch(entry ->
                entry.lastSuccessfulStage().ordinal() >= Stage.STRUCTURE_EXTRACTION.ordinal());
        if (!requested) return;
        String warning;
        try {
            warning = declarationFactsWarning(session.declarationFacts(source), source);
        } catch (IOException | RuntimeException error) {
            warning = error.getClass().getSimpleName() + ": " + error.getMessage();
        }
        if (warning != null) {
            err.println("heap-mapper: declaration facts were not read: " + warning);
        }
    }

    static String declarationFactsWarning(DeclarationFacts facts, Path source) {
        if (!facts.technicalFailure()) return null;
        return source.getFileName() + ": " + facts.status() + ": " + facts.diagnostic();
    }

    private static String compact(String diagnostic) {
        if (diagnostic == null) return null;
        String value = diagnostic.strip().replaceAll("\\s+", " ");
        if (value.length() <= MAX_DIAGNOSTIC_LENGTH) return value;
        return value.substring(0, MAX_DIAGNOSTIC_LENGTH) + "...";
    }

    private static long elapsed(long started) {
        return Math.max(0L, System.nanoTime() - started);
    }

    private record Options(
            Path source, SourceLanguage language, Path joernCli, boolean execute, Path outputDir) {}
}
