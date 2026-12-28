package heapmapper.cpg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class CpgSliceJsonReader {

    private static final ObjectMapper JSON = new ObjectMapper();

    private CpgSliceJsonReader() {}

    public static CpgSlice read(Path file) throws IOException {
        return parse(JSON.readTree(file.toFile()));
    }

    public static CpgSlice readString(String json) throws IOException {
        return parse(JSON.readTree(json));
    }

    public static CpgSlice parse(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("CPG slice JSON must be an object");
        }

        int schemaVersion = requiredInt(root, "schema_version");
        if (schemaVersion != CpgSlice.CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "unsupported CPG slice schema_version: " + schemaVersion);
        }
        CpgTarget target = parseTarget(requiredObject(root, "target"));
        CpgMethod method = parseMethod(requiredObject(root, "method"));
        List<CpgTypeDecl> types = parseTypes(requiredArray(root, "types"));
        List<CpgNode> nodes = parseNodes(requiredArray(root, "nodes"));
        List<CpgEdge> edges = parseEdges(requiredArray(root, "edges"));
        return new CpgSlice(schemaVersion, target, method, types, nodes, edges);
    }

    private static CpgTarget parseTarget(JsonNode node) {
        return new CpgTarget(
                new TargetPoint(
                        requiredString(node, "function"),
                        parseLocation(requiredObject(node, "location"))),
                requiredString(node, "node_id"));
    }

    private static CpgMethod parseMethod(JsonNode node) {
        var parameters = new ArrayList<CpgMethod.Parameter>();
        for (JsonNode parameter : requiredArray(node, "parameters")) {
            requireObjectValue(parameter, "method parameter");
            parameters.add(new CpgMethod.Parameter(
                    requiredString(parameter, "id"),
                    requiredString(parameter, "name"),
                    requiredString(parameter, "type_id"),
                    requiredInt(parameter, "pointer_depth"),
                    requiredInt(parameter, "index"),
                    parseLocation(requiredObject(parameter, "location"))));
        }
        return new CpgMethod(
                requiredString(node, "id"),
                requiredString(node, "name"),
                requiredString(node, "full_name"),
                requiredString(node, "return_type_id"),
                parseLocation(requiredObject(node, "location")),
                parameters);
    }

    private static List<CpgTypeDecl> parseTypes(JsonNode array) {
        var types = new ArrayList<CpgTypeDecl>();
        for (JsonNode node : array) {
            requireObjectValue(node, "CPG type");
            var fields = new ArrayList<CpgTypeDecl.Field>();
            for (JsonNode field : requiredArray(node, "fields")) {
                requireObjectValue(field, "CPG type field");
                CpgTypeDecl.FieldKind kind =
                        requiredEnum(field, "kind", CpgTypeDecl.FieldKind.class);
                fields.add(new CpgTypeDecl.Field(
                        requiredString(field, "name"),
                        kind,
                        requiredString(field, "type_id"),
                        optionalString(field, "referenced_type_id"),
                        optionalInt(
                                field,
                                "pointer_depth",
                                kind == CpgTypeDecl.FieldKind.POINTER
                                                || kind == CpgTypeDecl.FieldKind.FUNCTION_POINTER
                                        ? 1
                                        : 0),
                        parseLocation(requiredObject(field, "location"))));
            }
            types.add(new CpgTypeDecl(
                    requiredString(node, "id"),
                    requiredString(node, "name"),
                    requiredEnum(node, "kind", CpgTypeDecl.Kind.class),
                    parseLocation(requiredObject(node, "location")),
                    fields));
        }
        return types;
    }

    private static List<CpgNode> parseNodes(JsonNode array) {
        var nodes = new ArrayList<CpgNode>();
        for (JsonNode node : array) {
            requireObjectValue(node, "CPG node");
            nodes.add(new CpgNode(
                    requiredString(node, "id"),
                    requiredEnum(node, "kind", CpgNode.Kind.class),
                    requiredStringAllowBlank(node, "code"),
                    optionalString(node, "type_id"),
                    parseLocation(requiredObject(node, "location")),
                    parseSymbols(requiredArray(node, "definitions")),
                    parseSymbols(requiredArray(node, "uses")),
                    parseFieldAccesses(requiredArray(node, "field_accesses")),
                    parseExpression(node.get("expression")),
                    parseCall(node.get("call"))));
        }
        return nodes;
    }

    private static List<CpgNode.Symbol> parseSymbols(JsonNode array) {
        var symbols = new ArrayList<CpgNode.Symbol>();
        for (JsonNode node : array) {
            requireObjectValue(node, "CPG symbol");
            symbols.add(new CpgNode.Symbol(
                    requiredString(node, "id"),
                    requiredString(node, "declaration_id"),
                    requiredString(node, "name"),
                    requiredString(node, "type_id"),
                    requiredInt(node, "pointer_depth"),
                    node.hasNonNull("location") ? parseLocation(node.get("location")) : null));
        }
        return symbols;
    }

    private static List<CpgNode.FieldAccess> parseFieldAccesses(JsonNode array) {
        var accesses = new ArrayList<CpgNode.FieldAccess>();
        for (JsonNode node : array) {
            requireObjectValue(node, "CPG field access");
            accesses.add(new CpgNode.FieldAccess(
                    requiredString(node, "base_symbol_id"),
                    requiredString(node, "field_name"),
                    requiredString(node, "owner_type_id"),
                    requiredString(node, "result_type_id"),
                    requiredEnum(node, "access", CpgNode.AccessKind.class)));
        }
        return accesses;
    }

    private static CpgExpression parseExpression(JsonNode node) {
        if (node == null || node.isNull()) return null;
        requireObjectValue(node, "CPG expression");
        String kind = requiredString(node, "kind").toUpperCase(Locale.ROOT);
        return switch (kind) {
            case "SYMBOL" -> new CpgExpression.SymbolRef(
                    requiredString(node, "symbol_id"));
            case "NULL" -> new CpgExpression.NullLiteral();
            case "INTEGER" -> new CpgExpression.IntegerLiteral(
                    requiredInt(node, "value"));
            case "FIELD" -> new CpgExpression.FieldRef(
                    requiredString(node, "base_symbol_id"),
                    requiredString(node, "field_name"),
                    requiredString(node, "owner_type_id"),
                    requiredString(node, "result_type_id"));
            case "ADDRESS_OF" -> new CpgExpression.AddressOf(
                    requiredString(node, "symbol_id"));
            case "BINARY" -> new CpgExpression.Binary(
                    requiredEnum(node, "operator", CpgExpression.BinaryOperator.class),
                    parseRequiredExpression(node, "left"),
                    parseRequiredExpression(node, "right"));
            default -> throw new IllegalArgumentException(
                    "unsupported expression kind '" + kind + "'");
        };
    }

    private static CpgExpression parseRequiredExpression(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException(
                    "CPG expression is missing object '" + key + "'");
        }
        return parseExpression(value);
    }

    private static CpgNode.Call parseCall(JsonNode node) {
        if (node == null || node.isNull()) return null;
        requireObjectValue(node, "CPG call");
        var arguments = new ArrayList<String>();
        for (JsonNode argument : requiredArray(node, "argument_symbol_ids")) {
            if (!argument.isTextual() || argument.asText().isBlank()) {
                throw new IllegalArgumentException(
                        "call argument symbol id must be a non-blank string");
            }
            arguments.add(argument.asText().strip());
        }
        return new CpgNode.Call(
                requiredString(node, "name"),
                optionalString(node, "full_name"),
                requiredEnum(node, "kind", CpgNode.CallKind.class),
                arguments);
    }

    private static List<CpgEdge> parseEdges(JsonNode array) {
        var edges = new ArrayList<CpgEdge>();
        for (JsonNode node : array) {
            requireObjectValue(node, "CPG edge");
            edges.add(new CpgEdge(
                    requiredString(node, "source_id"),
                    requiredString(node, "target_id"),
                    requiredEnum(node, "kind", CpgEdge.Kind.class),
                    requiredEnum(node, "branch", CpgEdge.BranchPolarity.class),
                    optionalString(node, "symbol_id")));
        }
        return edges;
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
                requiredString(node, "file"),
                requiredInt(node, "line"),
                columnValue);
    }

    private static JsonNode requiredObject(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException("CPG slice is missing object '" + key + "'");
        }
        return value;
    }

    private static JsonNode requiredArray(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isArray()) {
            throw new IllegalArgumentException("CPG slice is missing array '" + key + "'");
        }
        return value;
    }

    private static String requiredString(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "CPG slice is missing non-blank string '" + key + "'");
        }
        return value.asText().strip();
    }

    private static String requiredStringAllowBlank(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException("CPG slice is missing string '" + key + "'");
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
            throw new IllegalArgumentException("CPG slice is missing integer '" + key + "'");
        }
        return value.intValue();
    }

    private static int optionalInt(JsonNode node, String key, int defaultValue) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) return defaultValue;
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException("'" + key + "' must be an integer");
        }
        return value.intValue();
    }

    private static <T extends Enum<T>> T requiredEnum(
            JsonNode node,
            String key,
            Class<T> enumType) {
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
        if (!node.isObject()) {
            throw new IllegalArgumentException(label + " must be an object");
        }
    }
}
