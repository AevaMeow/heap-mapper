package heapmapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.cpg.DeclarationFacts;
import heapmapper.cpg.OperationCandidate;
import heapmapper.cpg.TargetPoint;
import heapmapper.execution.ControlArtifactExport;
import heapmapper.execution.ExecutableStage;
import heapmapper.execution.ExecutableTestConfiguration;
import heapmapper.execution.InputOwnership;
import heapmapper.execution.LeakCheckResult;
import heapmapper.execution.LeakCheckMode;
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
import java.nio.file.LinkOption;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
                var stage = new ExecutableStage(ExecutableTestConfiguration.defaults(), options.leakCheck());
                SourceTargetExecutionResult execution = options.execute()
                        ? new SourceTargetExecutionOrchestrator(request -> stage.execute(request, export)).process(preparation)
                        : null;
                Map<Integer, String> leakLogs = saveLeakLogs(options, execution);

                Map<String, Object> report = report(
                        options,
                        catalog.candidates().size(),
                        kinds,
                        preparation,
                        execution,
                        export,
                        leakLogs,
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
        boolean checkLeaks = false;
        InputOwnership ownership = InputOwnership.UNSPECIFIED;
        boolean ownershipGiven = false;

        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--joern-cli" -> joernCli = optionValue(args, ++index, "--joern-cli");
                case "--execute" -> execute = true;
                case "--check-leaks" -> checkLeaks = true;
                case "--input-ownership" -> {
                    if (ownershipGiven) throw new IllegalArgumentException("duplicate --input-ownership");
                    ownership = LeakCheckMode.ownership(optionValue(args, ++index, "--input-ownership"));
                    ownershipGiven = true;
                }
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
        if ((checkLeaks || ownershipGiven) && !execute) {
            throw new IllegalArgumentException(
                    "--check-leaks and --input-ownership require --execute");
        }
        if (checkLeaks && !ownershipGiven) {
            System.err.println("heap-mapper: --check-leaks without --input-ownership: the ownership of the"
                    + " input objects is not defined, LeakSanitizer will run but its result is not a"
                    + " statement about input objects");
        }
        if (checkLeaks && ownership == InputOwnership.HARNESS_OWNED) {
            System.err.println("heap-mapper: --input-ownership HARNESS_OWNED is a contract given by the user for"
                    + " the whole call: the function does not release input objects; the model checks the path"
                    + " up to the target operation only");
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
        return new Options(sourcePath, language, joernPath, execute, outputDir,
                new LeakCheckMode(checkLeaks, ownership));
    }

    private static String optionValue(String[] args, int index, String option) {
        if (index >= args.length || args[index].startsWith("--")) {
            throw new IllegalArgumentException("missing value for " + option);
        }
        return args[index];
    }

    private static Map<Integer, String> saveLeakLogs(
            Options options, SourceTargetExecutionResult execution) throws IOException {
        Map<Integer, String> logs = new LinkedHashMap<>();
        if (execution == null || options.outputDir() == null) return logs;
        if (Files.exists(options.outputDir().resolve("report.json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("output directory already has a published report");
        }
        for (int index = 0; index < execution.entries().size(); index++) {
            var executionResult = execution.entries().get(index).execution();
            if (executionResult == null || !executionResult.leakCheck().requested()
                    || executionResult.leakCheck().exitCode() == null) continue;
            Files.createDirectories(options.outputDir());
            String name = String.format(Locale.ROOT, "leak-check-%03d.log", index + 1);
            Files.writeString(options.outputDir().resolve(name), executionResult.runtimeOutput());
            logs.put(index, name);
        }
        return logs;
    }

    private static Map<String, Object> report(
            Options options,
            int discoveredCandidates,
            Map<TargetPoint, OperationCandidate.Kind> kinds,
            SourceTargetBatchResult preparation,
            SourceTargetExecutionResult execution,
            ControlArtifactExport export,
            Map<Integer, String> leakLogs,
            SourceLanguage language,
            JoernSessionMetrics metrics,
            long totalNanos) {
        var report = new LinkedHashMap<String, Object>();
        report.put("command", "analyze-source");
        report.put("source", options.source().toString());
        report.put("language", language.name());
        report.put("mode", options.execute() ? "GENERATE_AND_EXECUTE" : "GENERATE_ONLY");
        report.put("discovered_candidates", discoveredCandidates);
        report.put("targets", targetReports(kinds, preparation, execution, export, leakLogs));
        report.put("timings", timingReport(metrics, totalNanos));
        return report;
    }

    private static List<Map<String, Object>> targetReports(
            Map<TargetPoint, OperationCandidate.Kind> kinds,
            SourceTargetBatchResult preparation,
            SourceTargetExecutionResult execution, ControlArtifactExport export,
            Map<Integer, String> leakLogs) {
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
            if (executed != null) {
                target.put("leak_check", leakCheckReport(
                        executed.execution() == null ? LeakCheckResult.NOT_REQUESTED : executed.execution().leakCheck(),
                        leakLogs.get(index)));
            }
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

    private static Map<String, Object> leakCheckReport(LeakCheckResult leak, String runtimeLog) {
        var report = new LinkedHashMap<String, Object>();
        report.put("status", leak.status().name());
        report.put("requested", leak.requested());
        report.put("applied", leak.applied());
        report.put("detect_leaks", leak.applied() ? "1" : "0");
        report.put("ownership", leak.ownership().name());
        report.put("ownership_source", !leak.requested() ? null
                : leak.ownership() == InputOwnership.UNSPECIFIED ? "NOT_DEFINED" : "USER_CONTRACT");
        report.put("contract_scope", leak.requested() ? "WHOLE_CALL" : null);
        report.put("model_released_before_target",
                leak.requested() ? leak.modelReleasedInputObjects() : null);
        report.put("refusal_reason", enumName(leak.refusalReason()));
        report.put("availability", leak.availability() == null ? null
                : Map.of("status", leak.availability().status().name(),
                        "detail", compact(leak.availability().detail())));
        report.put("target_reached", leak.targetReached());
        report.put("exit_code", leak.exitCode());
        report.put("timed_out", leak.timedOut());
        report.put("output_limit_exceeded", leak.outputLimitExceeded());
        report.put("leaked_objects", leak.leakedObjects());
        report.put("leaked_bytes", leak.leakedBytes());
        report.put("report_lines", leak.reportLines());
        report.put("runtime_log", runtimeLog);
        report.put("diagnostic", compact(leak.diagnostic()));
        return report;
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
        var metadata = result.artifacts() == null || result.artifacts().generatedTestData() == null
                ? null : result.artifacts().generatedTestData().metadata();
        report.put("model_status", metadata == null ? null : metadata.replayStatus().name());
        report.put("model_violation_kind", metadata == null ? null : enumName(metadata.replayViolationKind()));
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
            Path source, SourceLanguage language, Path joernCli, boolean execute, Path outputDir,
            LeakCheckMode leakCheck) {}
}
