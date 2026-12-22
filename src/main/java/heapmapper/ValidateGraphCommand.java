package heapmapper;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.graph.InputGraphValidator;
import heapmapper.graph.InputGraphValidator.Assessment;
import heapmapper.graph.InputGraphValidator.Inspection;
import heapmapper.graph.InputGraphValidator.Status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static heapmapper.graph.InputGraphValidator.Status.*;

/** Observes a saved JSON graph without opening any other artifact of the test package. */
final class ValidateGraphCommand {
    static final String USAGE = "heap-mapper validate-graph <test-data.json> [--requirements <task.json>] --output-dir <new-directory>";
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    private record Options(Path graph, Path requirements, Path output) {
        static Options parse(String[] args) {
            Path graph = null, requirements = null, output = null;
            for (int i = 0; i < args.length; i++) {
                String key = args[i];
                if (key.isBlank()) throw new IllegalArgumentException("empty argument");
                if (!key.startsWith("--")) {
                    if (graph != null) throw new IllegalArgumentException("expected one input graph");
                    graph = Path.of(key);
                } else {
                    if (++i == args.length || args[i].isBlank() || args[i].startsWith("--")) throw new IllegalArgumentException("missing value for " + key);
                    if (key.equals("--requirements") && requirements == null) requirements = Path.of(args[i]);
                    else if (key.equals("--output-dir") && output == null) output = Path.of(args[i]);
                    else throw new IllegalArgumentException("unknown or repeated option " + key);
                }
            }
            if (graph == null || output == null) throw new IllegalArgumentException("graph and output directory required");
            return new Options(graph, requirements, output.toAbsolutePath().normalize());
        }
    }

    static int run(String[] args) {
        try {
            Options opt = Options.parse(args);
            var report = new LinkedHashMap<String, Object>();
            report.put("command", "validate-graph");
            report.put("graph", opt.graph.toString());
            report.put("requirements", opt.requirements == null ? null : opt.requirements.toString());
            Inspection graph = inspect(opt.graph, report);
            report.put("representation", graph.assessment());
            report.put("facts", graph.facts());
            Assessment task = policy(opt.requirements, graph, report);
            report.put("task", task);
            Status status = graph.assessment().status();
            if (status == VALID && opt.requirements != null) status = task.status();
            report.put("status", status);
            String json = JSON.writeValueAsString(report);
            Path out = opt.output;
            if (out.startsWith(opt.graph.toAbsolutePath().normalize()) || opt.requirements != null
                    && out.startsWith(opt.requirements.toAbsolutePath().normalize()) || out.getParent() == null)
                throw new IOException("invalid output directory");
            Files.createDirectories(out.getParent());
            Files.createDirectory(out);
            Path pending = Files.createTempFile(out, ".validation-", ".tmp");
            try {
                Files.writeString(pending, json);
                Files.createLink(out.resolve("validation-report.json"), pending);
            } finally { Files.deleteIfExists(pending); }
            System.out.println(json);
            return status == VALID ? 0 : 1;
        } catch (IllegalArgumentException error) {
            System.err.println("heap-mapper: " + error.getMessage() + "\n" + USAGE);
            return 2;
        } catch (IOException | SecurityException error) {
            System.err.println("heap-mapper: validation output: " + error);
            return 1;
        }
    }

    private static Inspection inspect(Path path, Map<String, Object> report) {
        // Native artifacts are evidence for a future adapter, not malformed JSON graphs.
        if (path.getFileName() != null && path.getFileName().toString().matches(".*\\.(ktest|cpp|cc|cxx)"))
            return new Inspection(Assessment.unavailable(NOT_EVALUATED, "native artifact requires a pre-call graph adapter"), null, null);
        try {
            return InputGraphValidator.inspect(document(path, report, "graph"));
        } catch (IOException | SecurityException error) {
            Status status = error instanceof NoSuchFileException ? NOT_EVALUATED : error instanceof Limit
                    || error instanceof StreamConstraintsException ? UNSUPPORTED : error instanceof JsonProcessingException ? INVALID : TECHNICAL_ERROR;
            return new Inspection(Assessment.unavailable(status, error.toString()), null, null);
        }
    }

    private static Assessment policy(Path path, Inspection graph, Map<String, Object> report) {
        if (path == null || graph.assessment().status() != VALID) return Assessment.unavailable(NOT_EVALUATED,
                path == null ? "no task requirements supplied" : "representation not validated");
        try {
            JsonNode policy = document(path, report, "requirements");
            report.put("task_requirements", policy);
            return InputGraphValidator.evaluate(graph, policy);
        } catch (IOException | SecurityException error) {
            return Assessment.unavailable(error instanceof Limit || error instanceof StreamConstraintsException
                    ? UNSUPPORTED : TECHNICAL_ERROR, error.toString());
        }
    }

    private static final class Limit extends IOException {
        Limit() { super("document exceeds reader budget (8 MiB)"); }
    }

    private static JsonNode document(Path path, Map<String, Object> report, String label) throws IOException {
        if (Files.exists(path) && !Files.isRegularFile(path)) throw new IOException("not a regular file: " + path);
        try (var in = Files.newInputStream(path)) {
            int limit = 8 * 1024 * 1024;
            byte[] bytes = in.readNBytes(limit + 1);
            if (bytes.length > limit) throw new Limit();
            report.put(label + "_sha256", SourceDigest.sha256(bytes));
            return JSON.readTree(bytes);
        }
    }
}
