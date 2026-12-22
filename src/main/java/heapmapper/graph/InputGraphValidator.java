package heapmapper.graph;

import com.fasterxml.jackson.databind.JsonNode;
import heapmapper.model.FieldModel;
import heapmapper.model.StructureModel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Checks a complete pre-call JSON observation. Object identity is the opaque ID, never a traversal path. */
public final class InputGraphValidator {
    private InputGraphValidator() {}

    public enum Status { VALID, INVALID, NOT_EVALUATED, UNSUPPORTED, TECHNICAL_ERROR }
    public record Issue(String rule, String location, String detail) {}
    public record Assessment(Status status, List<String> checked, List<Issue> issues) {
        public static Assessment unavailable(Status status, String reason) {
            return new Assessment(status, List.of(), List.of(new Issue("availability", "$", reason)));
        }
    }
    public record Facts(int objects, int reachable, boolean nullRoot, boolean cycle,
                        boolean sharedTarget, int maxNonNullOutdegree) {}
    public record Inspection(Assessment assessment, Facts facts, StructureModel structure) {}

    private static final class Audit {
        final Set<String> checked = new LinkedHashSet<>();
        final List<Issue> issues = new ArrayList<>();
        void check(String rule, String location, boolean ok, String detail) {
            checked.add(rule);
            if (!ok) issues.add(new Issue(rule, location, detail));
        }
        Assessment finish(Status status) { return new Assessment(status, List.copyOf(checked), List.copyOf(issues)); }
        Assessment finish() { return finish(issues.isEmpty() ? Status.VALID : Status.INVALID); }
    }

    private static final class Unsupported extends IllegalArgumentException {
        Unsupported(String reason) { super(reason); }
    }

    public static Inspection inspect(JsonNode graph) {
        var a = new Audit();
        a.checked.add("format");
        try {
            if (graph == null || !graph.isObject()) throw new IllegalArgumentException("expected a graph object");
            knownKeys(graph, Set.of("root_variable", "root", "objects", "structure"));
            text(graph, "root_variable");
            JsonNode root = graph.path("root");
            if (!pointer(root)) throw new IllegalArgumentException("root must be an ID or explicit null");
            JsonNode objects = graph.path("objects");
            if (!objects.isArray()) throw new IllegalArgumentException("objects must be an array");
            a.checked.add("schema");
            StructureModel type = schema(graph.path("structure"));
            Set<String> ints = names(type.integerFields()), ptrs = names(type.pointerFields());
            var edges = new LinkedHashMap<String, List<String>>();
            for (int i = 0; i < objects.size(); i++) {
                JsonNode obj = objects.get(i);
                knownKeys(obj, Set.of("id", "type", "integers", "pointers"));
                String at = "objects[" + i + "]";
                String id = obj.path("id").textValue();
                var outgoing = new ArrayList<String>();
                boolean unique = id != null && !id.isBlank() && edges.putIfAbsent(id, outgoing) == null;
                a.check("object_identity", at, unique, "expected unique nonblank ID: " + id);
                a.check("object_type", at, type.name().equals(obj.path("type").textValue()), "expected " + type.name());
                checkFields(a, at + ".integers", obj.path("integers"), ints, false, outgoing);
                checkFields(a, at + ".pointers", obj.path("pointers"), ptrs, true, outgoing);
            }
            a.check("root_reference", "root", root.isNull() || edges.containsKey(root.textValue()), "unknown ID: " + root);
            edges.forEach((id, children) -> children.forEach(child ->
                    a.check("field_reference", id, edges.containsKey(child), "unknown ID: " + child)));
            return new Inspection(a.finish(), a.issues.isEmpty() ? facts(root.textValue(), edges) : null, type);
        } catch (IllegalArgumentException error) {
            a.issues.add(new Issue("declaration", "$", error.getMessage()));
            return new Inspection(a.finish(error instanceof Unsupported ? Status.UNSUPPORTED : Status.INVALID), null, null);
        }
    }

    private static boolean pointer(JsonNode value) {
        return value.isNull() || value.isTextual() && !value.textValue().isBlank();
    }

    private static String text(JsonNode node, String key) {
        String s = node.path(key).textValue();
        if (s == null || s.isBlank()) throw new IllegalArgumentException("missing or invalid " + key);
        return s;
    }

    private static StructureModel schema(JsonNode node) {
        knownKeys(node, Set.of("name", "fields"));
        String type = text(node, "name");
        if (!node.path("fields").isArray()) throw new IllegalArgumentException("expected structure.fields array");
        var fields = new ArrayList<FieldModel>();
        for (var field : node.get("fields")) {
            knownKeys(field, Set.of("name", "kind", "target"));
            String name = text(field, "name");
            switch (text(field, "kind")) {
                case "INT" -> {
                    if (field.hasNonNull("target")) throw new IllegalArgumentException("unexpected target for INT " + name);
                    fields.add(FieldModel.intField(name));
                }
                case "POINTER" -> {
                    String target = text(field, "target");
                    if (!type.equals(target)) throw new Unsupported("non-self pointer target: " + target);
                    fields.add(FieldModel.pointerField(name, target));
                }
                default -> throw new Unsupported("unsupported field kind: " + field.get("kind"));
            }
        }
        return new StructureModel(type, fields);
    }

    private static void knownKeys(JsonNode obj, Set<String> keys) {
        obj.fieldNames().forEachRemaining(k -> { if (!keys.contains(k)) throw new Unsupported("unexpected property: " + k); });
    }

    private static Set<String> names(List<FieldModel> fields) {
        Set<String> result = new LinkedHashSet<>();
        fields.forEach(f -> result.add(f.name()));
        return result;
    }

    private static void checkFields(Audit a, String at, JsonNode values, Set<String> names,
                                    boolean pointers, List<String> outgoing) {
        Set<String> keys = new HashSet<>();
        values.fieldNames().forEachRemaining(keys::add);
        a.check("field_set", at, values.isObject() && names.equals(keys), "field names must match the declared field set");
        values.fields().forEachRemaining(e -> {
            var v = e.getValue();
            a.check("field_value", at + "." + e.getKey(), pointers ? pointer(v) : v.isIntegralNumber() && v.canConvertToInt(),
                    pointers ? "expected null or nonblank ID" : "expected signed 32-bit integer");
            if (pointers && v.isTextual()) outgoing.add(v.textValue());
        });
    }

    private static Facts facts(String root, Map<String, List<String>> edges) {
        var queue = new ArrayDeque<String>();
        Set<String> reachable = new HashSet<>();
        if (root != null) queue.add(root);
        while (!queue.isEmpty()) {
            String id = queue.removeFirst();
            if (reachable.add(id)) queue.addAll(edges.get(id));
        }
        // Kahn's algorithm over ALL components. Count field slots, including parallel edges.
        var incoming = new HashMap<String, Integer>();
        edges.keySet().forEach(id -> incoming.put(id, 0));
        int maxOut = 0;
        for (var children : edges.values()) {
            maxOut = Math.max(maxOut, children.size());
            children.forEach(id -> incoming.merge(id, 1, Integer::sum));
        }
        boolean shared = incoming.values().stream().anyMatch(n -> n > 1);
        incoming.forEach((id, n) -> { if (n == 0) queue.add(id); });
        int removed = 0;
        while (!queue.isEmpty()) {
            removed++;
            for (String id : edges.get(queue.removeFirst())) if (incoming.merge(id, -1, Integer::sum) == 0) queue.add(id);
        }
        return new Facts(edges.size(), reachable.size(), root == null, removed < edges.size(), shared, maxOut);
    }

    /** The optional task profile applies only to a well-formed graph. Bad profiles do not invalidate it. */
    public static Assessment evaluate(Inspection graph, JsonNode policy) {
        Facts f = graph.facts();
        if (f == null) return Assessment.unavailable(Status.NOT_EVALUATED, "no complete well-formed graph");
        if (policy == null || !policy.isObject()) return Assessment.unavailable(Status.TECHNICAL_ERROR, "expected a requirements object");
        var a = new Audit();
        try {
            policy.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode v = entry.getValue();
                boolean ok = switch (key) {
                    case "structure" -> graph.structure().equals(schema(v));
                    case "max_objects" -> {
                        if (!v.isIntegralNumber() || !v.canConvertToInt() || v.intValue() < 0)
                            throw new IllegalArgumentException("expected nonnegative int: " + key);
                        yield f.objects <= v.intValue();
                    }
                    case "allow_null_root", "allow_cycles", "allow_shared" -> {
                        if (!v.isBoolean()) throw new IllegalArgumentException("expected boolean: " + key);
                        boolean present = switch (key) {
                            case "allow_cycles" -> f.cycle;
                            case "allow_shared" -> f.sharedTarget;
                            default -> f.nullRoot;
                        };
                        yield v.booleanValue() || !present;
                    }
                    case "shape" -> {
                        if (!v.isTextual()) throw new IllegalArgumentException("expected a shape name");
                        yield switch (v.textValue()) {
                            case "ROOT_REACHABLE" -> f.reachable == f.objects;
                            case "LINEAR_LIST" -> f.reachable == f.objects && !f.cycle && f.maxNonNullOutdegree <= 1;
                            default -> throw new Unsupported("unsupported shape: " + v);
                        };
                    }
                    default -> throw new Unsupported("unsupported requirement: " + key);
                };
                a.check(key, "task", ok, "requirement not met: " + key + "=" + v);
            });
            return a.finish();
        } catch (IllegalArgumentException error) {
            a.issues.add(new Issue("requirements", "task", error.getMessage()));
            return a.finish(error instanceof Unsupported ? Status.UNSUPPORTED : Status.TECHNICAL_ERROR);
        }
    }
}
