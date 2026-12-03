package heapmapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.cpg.OperationCandidate;
import heapmapper.cpg.TargetPoint;
import heapmapper.frontend.JoernSessionMetrics;
import heapmapper.frontend.JoernSourceFrontend;
import heapmapper.frontend.SourceLanguage;
import heapmapper.pipeline.SourceTargetBatchOrchestrator;
import heapmapper.pipeline.SourceTargetBatchResult;
import heapmapper.pipeline.SourceTargetExecutionOrchestrator;
import heapmapper.pipeline.SourceTargetExecutionResult;

import java.io.IOException;
import java.nio.file.Files;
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
                var preparation = new SourceTargetBatchOrchestrator().process(slices);
                SourceTargetExecutionResult execution = options.execute()
                        ? new SourceTargetExecutionOrchestrator().process(preparation)
                        : null;

                Map<String, Object> report = report(
                        options,
                        catalog.candidates().size(),
                        kinds,
                        preparation,
                        execution,
                        session.language(),
                        session.metrics(),
                        elapsed(started));
                System.out.println(JSON.writeValueAsString(report));
                return 0;
            }
        } catch (IllegalArgumentException error) {
            System.err.println("heap-mapper: " + compact(error.getMessage()));
            return 2;
        } catch (IOException error) {
            System.err.println("heap-mapper: " + compact(error.getMessage()));
            return 1;
        }
    }

    private static Options parse(String[] args) {
        String source = null;
        String configuredJoern = System.getProperty("heapmapper.joern.cli");
        String joernCli = configuredJoern == null || configuredJoern.isBlank()
                ? null
                : configuredJoern;
        boolean execute = false;

        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--joern-cli" -> joernCli = optionValue(args, ++index, "--joern-cli");
                case "--execute" -> execute = true;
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
        return new Options(sourcePath, language, joernPath, execute);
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
            SourceLanguage language,
            JoernSessionMetrics metrics,
            long totalNanos) {
        var report = new LinkedHashMap<String, Object>();
        report.put("command", "analyze-source");
        report.put("source", options.source().toString());
        report.put("language", language.name());
        report.put("mode", options.execute() ? "GENERATE_AND_EXECUTE" : "GENERATE_ONLY");
        report.put("discovered_candidates", discoveredCandidates);
        report.put("targets", targetReports(kinds, preparation, execution));
        report.put("timings", timingReport(metrics, totalNanos));
        return report;
    }

    private static List<Map<String, Object>> targetReports(
            Map<TargetPoint, OperationCandidate.Kind> kinds,
            SourceTargetBatchResult preparation,
            SourceTargetExecutionResult execution) {
        var results = new ArrayList<Map<String, Object>>(preparation.entries().size());
        for (int index = 0; index < preparation.entries().size(); index++) {
            SourceTargetBatchResult.TargetResult prepared = preparation.entries().get(index);
            SourceTargetExecutionResult.TargetResult executed = execution == null
                    ? null
                    : execution.entries().get(index);
            var target = new LinkedHashMap<String, Object>();
            target.put("kind", enumName(kinds.get(prepared.target())));
            target.put("function", prepared.target().function());
            target.put("file", prepared.target().location().file());
            target.put("line", prepared.target().location().line());
            target.put("column", prepared.target().location().column());
            target.put("preparation", preparationReport(prepared));
            target.put("execution", executed == null ? null : executionReport(executed));
            results.add(target);
        }
        return results;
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
            Path source, SourceLanguage language, Path joernCli, boolean execute) {}
}
