package heapmapper.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import heapmapper.SourceDigest;
import heapmapper.cpg.TargetPoint;
import heapmapper.generator.GeneratedTestData;
import heapmapper.model.PathOperation;
import heapmapper.model.ResultStatus;
import heapmapper.pipeline.SourceTargetBatchResult;
import heapmapper.pipeline.SourceTargetExecutionResult.CompilationStatus;
import heapmapper.pipeline.SourceTargetExecutionResult.RunStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Publishes generated control inputs and commits prepared bundles before the build. */
public final class ControlArtifactExport {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectWriter GRAPH_JSON = JSON.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final Path output;
    private final String sourceDigest;
    private final Map<TargetPoint, String> names = new LinkedHashMap<>();
    private final Map<TargetPoint, Map<String, Object>> results = new LinkedHashMap<>();
    private final Map<TargetPoint, Map<String, Object>> manifests = new LinkedHashMap<>();
    private boolean ownsTargets;

    public ControlArtifactExport(Path output, String sourceDigest, List<TargetPoint> targets) {
        this.output = output;
        this.sourceDigest = sourceDigest;
        for (int i = 0; i < targets.size(); i++) {
            if (names.put(targets.get(i), String.format(Locale.ROOT, "target-%03d", i + 1)) != null) {
                throw new IllegalArgumentException("duplicate export target");
            }
        }
    }

    private Map<String, Object> state(TargetPoint point) {
        return results.computeIfAbsent(point, ignored -> new LinkedHashMap<>(Map.of(
                "status", "NOT_EXPORTED", "test_data", "NOT_SAVED", "harness", "NOT_SAVED",
                "source_snapshot", "NOT_SAVED", "instrumented_source", "NOT_SAVED",
                "harness_preparation", "NOT_ATTEMPTED")));
    }

    public Map<String, Object> status(TargetPoint point) {
        return Map.copyOf(state(point));
    }

    public void recordPreparation(SourceTargetBatchResult.TargetResult prepared) {
        var result = state(prepared.target());
        if (prepared.status() != SourceTargetBatchResult.Status.GENERATED) {
            result.put("reason", "NO_GENERATED_DATA");
            return;
        }
        var artifacts = prepared.artifacts();
        var data = artifacts.generatedTestData();
        var operations = artifacts.translatedPath().document().operations();
        try {
            byte[] graph = GRAPH_JSON.writeValueAsBytes(initialHeap(data));
            result.put("generated_graph_sha256", SourceDigest.sha256(graph));
            String restriction = null;
            if (data.metadata().replayStatus() != ResultStatus.SAFE) restriction = "NON_SAFE_MODEL_RESULT";
            else if (operations.isEmpty() || !(operations.getLast() instanceof PathOperation.Deref
                    || operations.getLast() instanceof PathOperation.Free)) {
                restriction = "UNSUPPORTED_TARGET";
            } else if (!operations.subList(0, operations.size() - 1).stream().allMatch(op -> op instanceof PathOperation.Constraint
                        || op instanceof PathOperation.Deref || op instanceof PathOperation.Declare
                        || op instanceof PathOperation.Assign a
                        && a.lhs().matches("[A-Za-z_][A-Za-z0-9_]*"))) {
                restriction = "NON_READ_ONLY_PATH";
            }
            if (restriction != null) {
                result.put("reason", "OUTSIDE_CONTROL_SUBSET");
                result.put("reason_detail", restriction);
                return;
            }
            writeGraph(graph, directory(prepared.target(), result), result);
        } catch (IOException | SecurityException error) {
            recordError(result, error);
        }
    }

    void preparing(TargetPoint point) {
        state(point).put("harness_preparation", "NOT_PREPARED");
    }

    private void writeSource(byte[] original, String extension, Path dir, Map<String, Object> result) throws IOException {
        if (!sourceDigest.equals(SourceDigest.sha256(original))) throw new IOException("CPG source digest mismatch");
        Files.write(dir.resolve("source" + extension), original, CREATE_NEW);
        result.put("source_snapshot", "SAVED");
    }

    private static void writeInstrumented(byte[] bytes, String extension, Path dir, Map<String, Object> result) throws IOException {
        Path file = Files.write(dir.resolve("instrumented" + extension), bytes, CREATE_NEW);
        result.put("instrumented_source_sha256", SourceDigest.sha256(file));
        result.put("instrumented_source", "SAVED");
    }

    private static void writeGraph(byte[] graph, Path dir, Map<String, Object> result) throws IOException {
        Path file = Files.write(dir.resolve("test-data.json"), graph, CREATE_NEW);
        result.put("test_data_sha256", SourceDigest.sha256(file));
        result.put("test_data", "SAVED");
        result.put("status", "GRAPH_ONLY");
        result.remove("reason");
        result.remove("reason_detail");
    }

    private static void recordError(Map<String, Object> result, Exception error) {
        result.put("status", "FAILED");
        result.put("diagnostic", error.toString());
    }

    private Path directory(TargetPoint point, Map<String, Object> result) throws IOException {
        if (!names.containsKey(point)) throw new IOException("unexpected export target");
        Path targets = output.resolve("targets");
        if (Files.isSymbolicLink(output) || Files.exists(output.resolve("report.json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("output is a link or already has a published report");
        }
        if (!ownsTargets) {
            Files.createDirectories(output);
            Files.createDirectory(targets);
            ownsTargets = true;
        }
        if (!Files.isDirectory(targets, LinkOption.NOFOLLOW_LINKS)) throw new IOException("export namespace changed");
        Path dir = targets.resolve(names.get(point));
        if (!result.containsKey("directory")) {
            Files.createDirectory(dir);
            result.put("directory", output.relativize(dir).toString());
        } else if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("target directory changed");
        }
        return dir;
    }

    public boolean failed() {
        return results.values().stream().anyMatch(result -> "FAILED".equals(result.get("status"))
                || "FAILED".equals(result.get("metadata_update")));
    }

    /** False means publication was required but failed; retain the workspace and stop before compilation. */
    boolean publishPrepared(ExecutableTestRequest request, byte[] original,
              byte[] instrumented, String harness, String extension, List<String> compileArgs,
              Map<String, String> runtimeEnvironment, Path workspace) {
        TargetPoint point = request.slice().target().point();
        var result = state(point);
        result.put("harness_preparation", "PREPARED");
        if ("NOT_EXPORTED".equals(result.get("status"))) return true;
        if (!"FAILED".equals(result.get("status"))) {
            try {
                Path dir = directory(point, result);
                manifests.put(point, publish(dir, result, request, original, instrumented, harness, extension, compileArgs, runtimeEnvironment));
                result.put("metadata", result.get("directory") + "/metadata.json");
                result.put("status", "SAVED");
                return true;
            } catch (IOException | SecurityException error) {
                recordError(result, error);
            }
        }
        // The output may be on a different (full, read-only, etc.) filesystem.
        // Do not copy arbitrary process files, logs or executables into the fallback bundle.
        result.put("retained_workspace", workspace.toString());
        try {
            Path recovery = Files.createTempDirectory("heap-mapper-control-recovery-");
            result.put("recovery_directory", recovery.toString());
            publish(recovery, new LinkedHashMap<>(), request, original, instrumented, harness,
                    extension, compileArgs, runtimeEnvironment);
            result.put("recovery_status", "SAVED");
        } catch (IOException | SecurityException error) {
            result.put("recovery_status", "FAILED");
            result.put("recovery_diagnostic", error.toString());
        }
        return false;
    }

    private Map<String, Object> publish(Path dir, Map<String, Object> status, ExecutableTestRequest request,
                         byte[] original, byte[] instrumented, String harness, String extension,
                         List<String> compileArgs, Map<String, String> runtimeEnvironment) throws IOException {
        String graphDigest = (String) state(request.slice().target().point()).get("generated_graph_sha256");
        if (!"SAVED".equals(status.get("test_data"))) {
            byte[] graph = GRAPH_JSON.writeValueAsBytes(initialHeap(request.testData()));
            writeGraph(graph, dir, status);
        }
        if (!"SAVED".equals(status.get("source_snapshot"))) writeSource(original, extension, dir, status);
        if (!"SAVED".equals(status.get("instrumented_source"))) writeInstrumented(instrumented, extension, dir, status);
        byte[] code = harness.getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("harness" + extension), code, CREATE_NEW);
        status.put("harness", "SAVED");
        var hashes = Map.of("source" + extension, sourceDigest, "instrumented" + extension, SourceDigest.sha256(instrumented),
                "harness" + extension, SourceDigest.sha256(code), "test-data.json", graphDigest);
        for (var entry : hashes.entrySet()) {
            Path file = dir.resolve(entry.getKey());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !entry.getValue().equals(SourceDigest.sha256(file))) {
                throw new IOException("bundle checksum mismatch: " + entry.getKey());
            }
        }
        var point = request.slice().target().point();
        var metadata = new LinkedHashMap<String, Object>(Map.of("target", point, "id", names.get(point), "sha256", hashes,
                "compile_argv", compileArgs, "language", extension.equals(".c") ? "C" : "CXX17",
                "standard", extension.equals(".c") ? "c11" : "c++17",
                "dependency_closure", "NOT_VERIFIED", "runtime_environment", runtimeEnvironment));
        metadata.put("generation_status", "GENERATED");
        metadata.put("graph_export_status", "SAVED");
        metadata.put("harness_preparation_status", "PREPARED");
        metadata.put("artifact_export_status", "SAVED");
        metadata.put("compilation_status", CompilationStatus.NOT_ATTEMPTED);
        metadata.put("execution_status", RunStatus.NOT_ATTEMPTED);
        writeMetadata(dir, metadata, false);
        return metadata;
    }

    void update(TargetPoint point, CompilationStatus compilation, RunStatus execution, ExecutableTestResult outcome) {
        var initial = manifests.get(point);
        if (initial == null) return;
        var result = state(point);
        var metadata = new LinkedHashMap<>(initial);
        metadata.put("compilation_status", compilation);
        metadata.put("execution_status", execution);
        if (outcome != null) {
            metadata.put("stage_outcome", outcome.status());
            metadata.put("stage_exit_code", outcome.exitCode());
        }
        try {
            writeMetadata(directory(point, result), metadata, true);
        } catch (IOException | SecurityException error) {
            result.put("metadata_update", "FAILED");
            result.put("metadata_diagnostic", error.toString());
        }
    }

    private static void writeMetadata(Path dir, Map<String, Object> metadata, boolean update) throws IOException {
        Path destination = dir.resolve("metadata.json");
        Path pending = Files.createTempFile(dir, ".metadata-", ".tmp");
        try {
            JSON.writeValue(pending.toFile(), metadata);
            if (update) Files.move(pending, destination, ATOMIC_MOVE, REPLACE_EXISTING);
            else Files.createLink(destination, pending);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    // Whitelist only pre-call state; metadata contains terminal replay observations.
    static Map<String, Object> initialHeap(GeneratedTestData data) {
        var heap = new LinkedHashMap<String, Object>();
        heap.put("root_variable", data.rootVariable());
        heap.put("root", objectId(data.root()));
        heap.put("structure", data.structure());
        heap.put("objects", data.objects().stream().map(object -> {
            var pointers = new LinkedHashMap<String, String>();
            object.pointerFields().forEach((field, value) -> pointers.put(field, objectId(value)));
            var ints = new LinkedHashMap<String, Integer>();
            object.scalarFields().forEach((field, value) -> ints.put(field, value.value()));
            return Map.of("id", object.id(), "type", object.structureType(), "integers", ints, "pointers", pointers);
        }).toList());
        return heap;
    }

    private static String objectId(GeneratedTestData.PointerValue value) {
        return value instanceof GeneratedTestData.ObjectReference ref ? ref.objectId() : null;
    }
}
