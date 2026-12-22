package heapmapper;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Snapshot of one 2B.3 control export. No manifest string is used as a filesystem path. */
record ReplayPackage(String id, JsonNode target, String language, String standard, String extension,
                     JsonNode hashes, Map<String, byte[]> payload) {
    static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Pattern MARKER = Pattern.compile(
            "(?m)^    fputs\\(\"(HEAP_MAPPER_SOURCE_TARGET_REACHED:[0-9a-f]{32})\\\\n\", stderr\\);\\r?$");

    static ReplayPackage load(Path dir) throws IOException {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !dir.toRealPath().equals(dir))
            throw new IOException("expected a package directory without symbolic links");
        var m = JSON.readTree(read(dir.resolve("metadata.json"), 1024 * 1024));
        if (m == null || !m.isObject()) throw new IOException("invalid metadata.json");
        String id = text(m, "id");
        String language = text(m, "language"), standard = text(m, "standard");
        String ext;
        if (language.equals("C") && standard.equals("c11")) ext = ".c";
        else if (language.equals("CXX17") && standard.equals("c++17")) ext = ".cpp";
        else throw new IOException("unsupported language/standard");
        var target = m.path("target");
        text(target, "function");
        var loc = target.path("location");
        text(loc, "file"); // provenance only: the original source may no longer exist
        if (!positiveInt(loc.path("line")) || (loc.hasNonNull("column") && !positiveInt(loc.get("column"))))
            throw new IOException("invalid target position");
        for (var entry : Map.of("generation_status", "GENERATED", "graph_export_status", "SAVED",
                "harness_preparation_status", "PREPARED", "artifact_export_status", "SAVED").entrySet()) {
            if (!entry.getValue().equals(m.path(entry.getKey()).textValue()))
                throw new IOException("not a prepared 2B.3 bundle: " + entry.getKey());
        }
        var hashes = m.path("sha256");
        var files = new LinkedHashMap<String, byte[]>();
        if (!hashes.isObject() || hashes.size() != 4) throw new IOException("invalid sha256 manifest");
        for (String name : List.of("test-data.json", "source" + ext, "instrumented" + ext, "harness" + ext)) {
            if (!text(hashes, name).matches("[0-9a-f]{64}")) throw new IOException("invalid digest: " + name);
            files.put(name, read(dir.resolve(name), 8 * 1024 * 1024));
        }
        return new ReplayPackage(id, target, language, standard, ext, hashes, files);
    }

    private static boolean positiveInt(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue() > 0;
    }

    private static String text(JsonNode node, String key) throws IOException {
        if (!node.path(key).isTextual() || node.path(key).textValue().isBlank())
            throw new IOException("missing or invalid metadata field: " + key);
        return node.get(key).textValue();
    }

    private static byte[] read(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("missing or non-regular " + path.getFileName());
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = in.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("oversized " + path.getFileName());
            return bytes;
        }
    }

    Map<String, String> actualHashes() {
        var result = new LinkedHashMap<String, String>();
        payload.forEach((name, bytes) -> result.put(name, SourceDigest.sha256(bytes)));
        return result;
    }

    String prepare(Path workspace) throws IOException {
        var graph = JSON.readTree(payload.get("test-data.json"));
        if (graph == null || !graph.isObject()) throw new IOException("invalid test-data.json document");
        String harness = new String(payload.get("harness" + extension), StandardCharsets.UTF_8);
        String include = "#include \"instrumented" + extension + "\"";
        if (harness.lines().filter(include::equals).count() != 1) throw new IOException("expected sibling instrumented include");
        var marker = MARKER.matcher(harness);
        if (!marker.find()) throw new IOException("missing exported runtime marker");
        String token = marker.group(1);
        if (marker.find()) throw new IOException("ambiguous runtime marker");
        for (var entry : payload.entrySet()) {
            if (!entry.getKey().endsWith(extension)) continue;
            // Only the exported sibling and literal, basename-only system headers are portable here.
            String code = new String(entry.getValue(), StandardCharsets.UTF_8);
            for (String line : code.replaceAll("\\\\\\r?\\n", "").replaceAll("(?s)/\\*.*?\\*/", " ").lines().toList()) {
                String s = line.strip();
                if (!s.matches("(?:#|%:)\\s*(?:include|import).*")) continue;
                if (entry.getKey().equals("harness" + extension) && s.equals(include)) continue;
                if (!s.matches("#\\s*include\\s*<[A-Za-z0-9_][A-Za-z0-9_.]*>\\s*(?://.*)?"))
                    throw new IOException("unsupported include in " + entry.getKey());
            }
            Files.write(workspace.resolve(entry.getKey()), entry.getValue(), CREATE_NEW);
        }
        return token;
    }
}
