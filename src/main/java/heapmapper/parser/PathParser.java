package heapmapper.parser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.model.FieldModel;
import heapmapper.model.MemoryOrigin;
import heapmapper.model.PathDocument;
import heapmapper.model.PathOperation;
import heapmapper.model.PointerValue;
import heapmapper.model.StructureModel;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class PathParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static List<PathOperation> loadPath(Path file) throws IOException {
        return loadDocument(file).operations();
    }

    public static PathDocument loadDocument(Path file) throws IOException {
        return parseDocument(MAPPER.readTree(file.toFile()));
    }

    public static PathDocument parseDocument(JsonNode root) {
        StructureModel structure = StructureModel.defaultNode();
        String entryPointer = "p";
        String targetFunction = "target_function";

        if (root.isObject()) {
            if (root.has("structure")) {
                structure = parseStructure(root.get("structure"));
            }
            entryPointer = optionalString(root, "entry_pointer", entryPointer);
            targetFunction = optionalString(root, "target_function", targetFunction);
        }

        return new PathDocument(
                structure,
                entryPointer,
                targetFunction,
                parseOperations(root));
    }

    public static List<PathOperation> parseOperations(JsonNode root) {
        JsonNode array;
        if (root.isArray()) {
            array = root;
        } else if (root.isObject() && root.has("path")) {
            array = root.get("path");
        } else {
            throw new IllegalArgumentException(
                    "path JSON must be a list or an object with a 'path' list");
        }
        if (!array.isArray()) {
            throw new IllegalArgumentException(
                    "path JSON must be a list or an object with a 'path' list");
        }

        var operations = new ArrayList<PathOperation>();
        for (JsonNode item : array) {
            operations.add(parseOperation(item));
        }
        return operations;
    }

    public static List<PathOperation> parseOperationsFromString(String json) throws IOException {
        return parseOperations(MAPPER.readTree(json));
    }

    public static PathDocument parseDocumentFromString(String json) throws IOException {
        return parseDocument(MAPPER.readTree(json));
    }

    private static PathOperation parseOperation(JsonNode item) {
        if (!item.isObject()) {
            throw new IllegalArgumentException(
                    "path operation must be an object, got: " + item);
        }
        JsonNode opNode = item.get("op");
        if (opNode == null || !opNode.isTextual()) {
            throw new IllegalArgumentException(
                    "path operation is missing string 'op': " + item);
        }
        return switch (opNode.asText()) {
            case "constraint" -> new PathOperation.Constraint(requiredString(item, "expr"));
            case "assign"     -> new PathOperation.Assign(
                    requiredString(item, "lhs"), requiredString(item, "rhs"));
            case "malloc"     -> new PathOperation.Malloc(requiredString(item, "var"));
            case "free"       -> new PathOperation.Free(requiredString(item, "var"));
            case "calloc"     -> new PathOperation.Calloc(requiredString(item, "var"));
            case "new"        -> new PathOperation.New(requiredString(item, "var"));
            case "new[]"      -> new PathOperation.NewArray(requiredString(item, "var"));
            case "delete"     -> new PathOperation.Delete(requiredString(item, "var"));
            case "delete[]"   -> new PathOperation.DeleteArray(requiredString(item, "var"));
            case "deref"      -> new PathOperation.Deref(requiredString(item, "expr"));
            case "declare"    -> new PathOperation.Declare(
                    requiredString(item, "var"), declarationState(requiredString(item, "state")));
            case "addr_of"    -> new PathOperation.AddrOf(
                    requiredString(item, "var"), objectOrigin(requiredString(item, "origin")));
            case "enter_scope" -> new PathOperation.EnterScope();
            case "leave_scope" -> new PathOperation.LeaveScope();
            default -> throw new IllegalArgumentException(
                    "unsupported path operation '" + opNode.asText() + "'");
        };
    }

    private static MemoryOrigin objectOrigin(String origin) {
        return switch (origin) {
            case "automatic" -> MemoryOrigin.AUTOMATIC;
            case "static"    -> MemoryOrigin.STATIC;
            case "unknown"   -> MemoryOrigin.UNKNOWN;
            default -> throw new IllegalArgumentException(
                    "unsupported object origin '" + origin
                            + "'; expected 'automatic', 'static' or 'unknown'");
        };
    }

    private static PointerValue declarationState(String state) {
        return switch (state) {
            case "uninitialized" -> new PointerValue.UninitializedPtr();
            case "null"          -> new PointerValue.NullPtr();
            case "unknown"       -> new PointerValue.UnknownPtr();
            default -> throw new IllegalArgumentException(
                    "unsupported pointer declaration state '" + state
                            + "'; expected 'uninitialized', 'null' or 'unknown'");
        };
    }

    private static String requiredString(JsonNode item, String key) {
        JsonNode node = item.get(key);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "path operation is missing string '" + key + "': " + item);
        }
        return node.asText().strip();
    }

    private static String optionalString(JsonNode item, String key, String defaultValue) {
        JsonNode node = item.get(key);
        if (node == null) return defaultValue;
        if (!node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException("'" + key + "' must be a non-blank string");
        }
        return node.asText().strip();
    }

    private static StructureModel parseStructure(JsonNode node) {
        if (!node.isObject()) {
            throw new IllegalArgumentException("'structure' must be an object");
        }
        String name = requiredString(node, "name");
        JsonNode fieldsNode = node.get("fields");
        if (fieldsNode == null || !fieldsNode.isArray()) {
            throw new IllegalArgumentException("structure is missing array 'fields'");
        }

        var fields = new ArrayList<FieldModel>();
        for (JsonNode fieldNode : fieldsNode) {
            if (!fieldNode.isObject()) {
                throw new IllegalArgumentException("structure field must be an object");
            }
            String fieldName = requiredString(fieldNode, "name");
            String type = requiredString(fieldNode, "type");
            fields.add(switch (type) {
                case "int" -> FieldModel.intField(fieldName);
                case "pointer" -> FieldModel.pointerField(
                        fieldName, requiredString(fieldNode, "target"));
                default -> throw new IllegalArgumentException(
                        "unsupported field type '" + type + "' for " + fieldName);
            });
        }
        return new StructureModel(name, fields);
    }
}
