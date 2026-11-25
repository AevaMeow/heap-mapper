package heapmapper.cpg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class OperationFlowGraphJsonReader {

    private static final ObjectMapper JSON = new ObjectMapper();

    private OperationFlowGraphJsonReader() {}

    public static OperationFlowGraph read(Path file) throws IOException {
        return parse(JSON.readTree(file.toFile()));
    }

    public static OperationFlowGraph readString(String json) throws IOException {
        return parse(JSON.readTree(json));
    }

    public static OperationFlowGraph parse(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("operation flow graph JSON must be an object");
        }
        int schemaVersion = requiredInt(root, "schema_version");
        if (schemaVersion != OperationFlowGraph.CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "unsupported operation flow graph schema_version: " + schemaVersion);
        }
        return new OperationFlowGraph(
                schemaVersion,
                requiredString(root, "source_file"),
                parseMethod(requiredObject(root, "method")),
                parseSymbols(requiredArray(root, "symbols")),
                parseDefinitions(requiredArray(root, "definitions")),
                parseOperations(requiredArray(root, "operations")),
                parseCfgEdges(requiredArray(root, "cfg_edges")));
    }

    private static OperationFlowGraph.Method parseMethod(JsonNode node) {
        return new OperationFlowGraph.Method(
                requiredString(node, "id"),
                requiredString(node, "name"),
                requiredString(node, "full_name"),
                parseLocation(requiredObject(node, "location")),
                requiredString(node, "entry_id"),
                requiredString(node, "exit_id"));
    }

    private static List<OperationFlowGraph.Symbol> parseSymbols(JsonNode array) {
        var result = new ArrayList<OperationFlowGraph.Symbol>();
        for (JsonNode node : array) {
            requireObjectValue(node, "operation flow symbol");
            result.add(new OperationFlowGraph.Symbol(
                    requiredString(node, "id"),
                    requiredString(node, "declaration_cpg_id"),
                    requiredEnum(node, "kind", OperationFlowGraph.Symbol.Kind.class),
                    requiredString(node, "name"),
                    requiredString(node, "type_name"),
                    requiredInt(node, "pointer_depth"),
                    parseLocation(requiredObject(node, "location"))));
        }
        return result;
    }

    private static List<OperationFlowGraph.Definition> parseDefinitions(JsonNode array) {
        var result = new ArrayList<OperationFlowGraph.Definition>();
        for (JsonNode node : array) {
            requireObjectValue(node, "operation flow definition");
            result.add(new OperationFlowGraph.Definition(
                    requiredString(node, "id"),
                    requiredString(node, "definition_cpg_id"),
                    requiredString(node, "symbol_id"),
                    requiredEnum(node, "origin", OperationFlowGraph.Definition.Origin.class),
                    stringArray(node, "source_definition_ids"),
                    optionalString(node, "producer_operation_id")));
        }
        return result;
    }

    private static List<OperationFlowGraph.Operation> parseOperations(JsonNode array) {
        var result = new ArrayList<OperationFlowGraph.Operation>();
        for (JsonNode node : array) {
            requireObjectValue(node, "operation flow operation");
            result.add(new OperationFlowGraph.Operation(
                    requiredString(node, "id"),
                    requiredString(node, "cpg_node_id"),
                    requiredEnum(node, "kind", OperationFlowGraph.Operation.Kind.class),
                    requiredEnum(node, "support", OperationFlowGraph.Operation.Support.class),
                    requiredStringAllowBlank(node, "code"),
                    parseLocation(requiredObject(node, "location")),
                    requiredBoolean(node, "entry_reachable"),
                    optionalString(node, "operand_symbol_id"),
                    stringArray(node, "reaching_definition_ids"),
                    optionalString(node, "field_name"),
                    optionalString(node, "defined_symbol_id"),
                    optionalString(node, "produced_definition_id"),
                    optionalString(node, "reason")));
        }
        return result;
    }

    private static List<OperationFlowGraph.CfgEdge> parseCfgEdges(JsonNode array) {
        var result = new ArrayList<OperationFlowGraph.CfgEdge>();
        for (JsonNode node : array) {
            requireObjectValue(node, "operation flow CFG edge");
            result.add(new OperationFlowGraph.CfgEdge(
                    requiredString(node, "source_id"),
                    requiredString(node, "target_id"),
                    requiredEnum(node, "branch", CpgEdge.BranchPolarity.class)));
        }
        return result;
    }

    private static SourceLocation parseLocation(JsonNode node) {
        JsonNode column = node.get("column");
        Integer columnValue = null;
        if (column != null && !column.isNull()) {
            if (!column.isIntegralNumber() || !column.canConvertToInt()) {
                throw new IllegalArgumentException("'column' must be an integer");
            }
            columnValue = column.intValue();
        }
        return new SourceLocation(
                requiredString(node, "file"), requiredInt(node, "line"), columnValue);
    }

    private static List<String> stringArray(JsonNode node, String key) {
        var result = new ArrayList<String>();
        for (JsonNode value : requiredArray(node, key)) {
            if (!value.isTextual() || value.asText().isBlank()) {
                throw new IllegalArgumentException("'" + key + "' entries must be strings");
            }
            result.add(value.asText().strip());
        }
        return result;
    }

    private static JsonNode requiredObject(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException(
                    "operation flow graph is missing object '" + key + "'");
        }
        return value;
    }

    private static JsonNode requiredArray(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isArray()) {
            throw new IllegalArgumentException(
                    "operation flow graph is missing array '" + key + "'");
        }
        return value;
    }

    private static String requiredString(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "operation flow graph is missing non-blank string '" + key + "'");
        }
        return value.asText().strip();
    }

    private static String requiredStringAllowBlank(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException(
                    "operation flow graph is missing string '" + key + "'");
        }
        return value.asText();
    }

    private static String optionalString(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("'" + key + "' must be a non-blank string");
        }
        return value.asText().strip();
    }

    private static int requiredInt(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException(
                    "operation flow graph is missing integer '" + key + "'");
        }
        return value.intValue();
    }

    private static boolean requiredBoolean(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isBoolean()) {
            throw new IllegalArgumentException(
                    "operation flow graph is missing boolean '" + key + "'");
        }
        return value.booleanValue();
    }

    private static <T extends Enum<T>> T requiredEnum(
            JsonNode node, String key, Class<T> enumType) {
        String value = requiredString(node, key).toUpperCase(Locale.ROOT);
        try {
            return Enum.valueOf(enumType, value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(
                    "unsupported " + key + " '" + value + "' for "
                            + enumType.getSimpleName());
        }
    }

    private static void requireObjectValue(JsonNode node, String label) {
        if (!node.isObject()) throw new IllegalArgumentException(label + " must be an object");
    }
}
