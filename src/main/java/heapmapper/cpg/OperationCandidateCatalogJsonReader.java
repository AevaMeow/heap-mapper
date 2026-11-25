package heapmapper.cpg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;

public final class OperationCandidateCatalogJsonReader {

    private static final ObjectMapper JSON = new ObjectMapper();

    private OperationCandidateCatalogJsonReader() {}

    public static OperationCandidateCatalog read(Path file) throws IOException {
        return parse(JSON.readTree(file.toFile()));
    }

    public static OperationCandidateCatalog readString(String json) throws IOException {
        return parse(JSON.readTree(json));
    }

    public static OperationCandidateCatalog parse(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("operation catalog JSON must be an object");
        }

        int schemaVersion = requiredInt(root, "schema_version");
        if (schemaVersion != OperationCandidateCatalog.CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "unsupported operation catalog schema_version: " + schemaVersion);
        }

        var candidates = new ArrayList<OperationCandidate>();
        for (JsonNode node : requiredArray(root, "candidates")) {
            if (!node.isObject()) {
                throw new IllegalArgumentException("operation candidate must be an object");
            }
            candidates.add(parseCandidate(node));
        }
        return new OperationCandidateCatalog(schemaVersion, candidates);
    }

    private static OperationCandidate parseCandidate(JsonNode node) {
        OperationCandidate.Kind kind = requiredKind(node);
        TargetPoint target = new TargetPoint(
                requiredString(node, "function"),
                parseLocation(requiredObject(node, "location")));
        String code = requiredString(node, "code");
        return switch (kind) {
            case FIELD_READ -> new OperationCandidate.FieldRead(
                    target,
                    code,
                    requiredString(node, "base_symbol"),
                    requiredString(node, "field_name"));
            case FREE -> new OperationCandidate.Free(
                    target,
                    code,
                    requiredString(node, "argument_symbol"));
        };
    }

    private static OperationCandidate.Kind requiredKind(JsonNode node) {
        String value = requiredString(node, "kind").toUpperCase(Locale.ROOT);
        try {
            return OperationCandidate.Kind.valueOf(value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("unsupported operation candidate kind '" + value + "'");
        }
    }

    private static SourceLocation parseLocation(JsonNode node) {
        JsonNode column = node.get("column");
        if (column == null || !column.isIntegralNumber() || !column.canConvertToInt()) {
            throw new IllegalArgumentException(
                    "operation candidate location requires integer 'column'");
        }
        return new SourceLocation(
                requiredString(node, "file"),
                requiredInt(node, "line"),
                column.intValue());
    }

    private static JsonNode requiredObject(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException(
                    "operation catalog is missing object '" + key + "'");
        }
        return value;
    }

    private static JsonNode requiredArray(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isArray()) {
            throw new IllegalArgumentException(
                    "operation catalog is missing array '" + key + "'");
        }
        return value;
    }

    private static String requiredString(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "operation catalog is missing non-blank string '" + key + "'");
        }
        return value.asText().strip();
    }

    private static int requiredInt(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException(
                    "operation catalog is missing integer '" + key + "'");
        }
        return value.intValue();
    }
}
