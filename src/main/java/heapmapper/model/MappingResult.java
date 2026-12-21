package heapmapper.model;

import java.util.*;

public final class MappingResult {

    private final Map<Integer, MemoryObject> objects;
    private final Map<String, PointerValue> variables;
    private final List<String> constraints;
    private final String targetFunction;
    private final String rootVariable;
    private final StructureModel structure;
    private final ResultStatus status;
    private final ViolationKind violationKind;
    private final String diagnostic;
    private final Integer terminalOperationIndex;

    public MappingResult(
            Map<Integer, MemoryObject> objects,
            Map<String, PointerValue> variables,
            List<String> constraints,
            String targetFunction,
            String rootVariable,
            StructureModel structure,
            ResultStatus status,
            ViolationKind violationKind,
            String diagnostic,
            Integer terminalOperationIndex) {
        this.objects = copyObjects(objects);
        this.variables = copyVariables(variables);
        this.constraints = Collections.unmodifiableList(copyConstraints(constraints));
        this.targetFunction = Objects.requireNonNull(targetFunction, "target function");
        this.rootVariable = Objects.requireNonNull(rootVariable, "root variable");
        this.structure = Objects.requireNonNull(structure, "structure");
        this.status = Objects.requireNonNull(status, "status");
        this.violationKind = violationKind;
        this.diagnostic = diagnostic == null ? "" : diagnostic;
        this.terminalOperationIndex = terminalOperationIndex;
        if (status == ResultStatus.VIOLATION && violationKind == null) {
            throw new IllegalArgumentException("VIOLATION result requires a violation kind");
        }
    }

    public MappingResult(
            Map<Integer, Map<String, Integer>> memory,
            Map<String, Integer> env,
            Map<FieldKey, Integer> values,
            Map<Integer, String> nodeStates,
            Set<Integer> inputAddresses,
            List<String> constraints,
            String targetFunction,
            String rootVariable,
            StructureModel structure,
            ResultStatus status,
            ViolationKind violationKind,
            String diagnostic,
            Integer terminalOperationIndex) {
        this(objectsFrom(memory, nodeStates, inputAddresses, values), variablesFrom(env),
                constraints, targetFunction, rootVariable, structure, status, violationKind,
                diagnostic, terminalOperationIndex);
    }

    public Map<Integer, MemoryObject> objects()         { return objects; }
    public Map<Integer, MemoryObject> inputStructure()  { return computeInputStructure(); }
    public Map<String, PointerValue> variables()        { return variables; }
    public MemoryObject object(int address)             { return objects.get(address); }
    public Map<Integer, Map<String, Integer>> memory()  { return legacyMemory(); }
    public Map<String, Integer> env()                   { return legacyEnv(); }
    public Map<FieldKey, Integer> values()              { return legacyValues(); }
    public Map<Integer, String> nodeStates()            { return legacyNodeStates(); }
    public Set<Integer> inputAddresses()                { return legacyInputAddresses(); }
    public List<String> constraints()                   { return constraints; }
    public String targetFunction()                      { return targetFunction; }
    public String rootVariable()                        { return rootVariable; }
    public StructureModel structure()                   { return structure; }
    public ResultStatus status()                        { return status; }
    public ViolationKind violationKind()                { return violationKind; }
    public String diagnostic()                          { return diagnostic; }
    public Integer terminalOperationIndex()             { return terminalOperationIndex; }

    public Map<Integer, Map<String, Integer>> pointerLinks() {
        var result = new TreeMap<Integer, Map<String, Integer>>();
        Map<Integer, Map<String, Integer>> memory = memory();
        for (int addr : inputAddresses()) {
            result.put(addr, new HashMap<>(memory.getOrDefault(addr, Map.of())));
        }
        return result;
    }

    public Map<Integer, Map<String, Integer>> numericValues() {
        var grouped = new TreeMap<Integer, Map<String, Integer>>();
        Set<Integer> inputAddresses = inputAddresses();
        for (var entry : values().entrySet()) {
            int addr = entry.getKey().address();
            if (inputAddresses.contains(addr)) {
                grouped.computeIfAbsent(addr, k -> new HashMap<>())
                        .put(entry.getKey().field(), entry.getValue());
            }
        }
        return grouped;
    }

    private Map<Integer, Map<String, Integer>> legacyMemory() {
        var result = new LinkedHashMap<Integer, Map<String, Integer>>();
        objects.forEach((address, object) -> {
            var fields = new LinkedHashMap<String, Integer>();
            object.pointerFields().forEach((field, value) -> {
                if (!(value instanceof PointerValue.UnknownPtr)) {
                    fields.put(field, legacyAddress(value, "object field " + address + "." + field));
                }
            });
            result.put(address, Collections.unmodifiableMap(fields));
        });
        return Collections.unmodifiableMap(result);
    }

    private Map<String, Integer> legacyEnv() {
        var result = new LinkedHashMap<String, Integer>();
        new TreeMap<>(variables).forEach((name, value) -> {
            if (!(value instanceof PointerValue.UnknownPtr)) {
                result.put(name, legacyAddress(value, "variable " + name));
            }
        });
        return Collections.unmodifiableMap(result);
    }

    private Map<Integer, MemoryObject> computeInputStructure() {
        var result = new LinkedHashMap<Integer, MemoryObject>();
        objects.forEach((address, object) -> {
            if (object.input()) result.put(address, entryState(object));
        });
        return Collections.unmodifiableMap(result);
    }

    private static MemoryObject entryState(MemoryObject object) {
        return object.lifetime() == LifetimeState.LIVE
                ? object
                : new MemoryObject(object.address(), object.origin(),
                        object.allocationFamily(), LifetimeState.LIVE, null, true,
                        object.pointerFields(), object.scalarFields());
    }

    private Map<FieldKey, Integer> legacyValues() {
        var result = new LinkedHashMap<FieldKey, Integer>();
        objects.forEach((address, object) -> object.scalarFields().forEach(
                (field, value) -> result.put(new FieldKey(address, field), value)));
        return Collections.unmodifiableMap(result);
    }

    private Map<Integer, String> legacyNodeStates() {
        var result = new LinkedHashMap<Integer, String>();
        objects.forEach((address, object) -> result.put(address,
                object.lifetime() == LifetimeState.LIVE ? "allocated" : "freed"));
        return Collections.unmodifiableMap(result);
    }

    private Set<Integer> legacyInputAddresses() {
        var result = new LinkedHashSet<Integer>();
        objects.forEach((address, object) -> {
            if (object.input()) result.add(address);
        });
        return Collections.unmodifiableSet(result);
    }

    private static Integer legacyAddress(PointerValue value, String location) {
        return switch (value) {
            case PointerValue.NullPtr() -> null;
            case PointerValue.KnownPtr(var address) -> address;
            case PointerValue.UninitializedPtr() -> throw new LegacyRepresentationException(
                    "legacy representation cannot express the uninitialized pointer at " + location);
            case PointerValue.UnknownPtr() -> throw new IllegalStateException(
                    "unknown pointer values are omitted before the legacy projection");
        };
    }

    private static Map<Integer, MemoryObject> copyObjects(Map<Integer, MemoryObject> objects) {
        Objects.requireNonNull(objects, "objects");
        var copy = new LinkedHashMap<Integer, MemoryObject>();
        objects.forEach((address, object) -> {
            Objects.requireNonNull(address, "object address");
            Objects.requireNonNull(object, "object");
            if (object.address() != address) {
                throw new IllegalArgumentException(
                        "object address " + object.address() + " differs from its key " + address);
            }
            copy.put(address, object);
        });
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, PointerValue> copyVariables(Map<String, PointerValue> variables) {
        Objects.requireNonNull(variables, "pointer variables");
        var copy = new LinkedHashMap<String, PointerValue>();
        variables.forEach((name, value) -> copy.put(
                Objects.requireNonNull(name, "pointer variable name"),
                Objects.requireNonNull(value, "pointer variable value")));
        return Collections.unmodifiableMap(copy);
    }

    private static Map<Integer, MemoryObject> objectsFrom(
            Map<Integer, Map<String, Integer>> memory,
            Map<Integer, String> nodeStates,
            Set<Integer> inputAddresses,
            Map<FieldKey, Integer> values) {
        Objects.requireNonNull(memory, "memory");
        Objects.requireNonNull(nodeStates, "node states");
        Objects.requireNonNull(inputAddresses, "input addresses");
        Objects.requireNonNull(values, "scalar values");
        if (!memory.keySet().equals(nodeStates.keySet())) {
            throw new IllegalArgumentException(
                    "legacy memory and node states describe different pseudo-addresses");
        }

        var objects = new LinkedHashMap<Integer, MemoryObject>();
        memory.forEach((address, fields) -> {
            Objects.requireNonNull(address, "memory address");
            Objects.requireNonNull(fields, "memory fields");
            LifetimeState lifetime;
            LifetimeEndReason reason = null;
            switch (Objects.requireNonNull(nodeStates.get(address), "node state")) {
                case "allocated" -> lifetime = LifetimeState.LIVE;
                case "freed" -> {
                    lifetime = LifetimeState.EXPIRED;
                    reason = LifetimeEndReason.DEALLOCATED;
                }
                default -> throw new IllegalArgumentException(
                        "unknown legacy node state: " + nodeStates.get(address));
            }
            var pointerFields = new LinkedHashMap<String, PointerValue>();
            fields.forEach((field, target) -> pointerFields.put(
                    Objects.requireNonNull(field, "memory field name"), legacyPointer(target)));
            objects.put(address, new MemoryObject(address, MemoryOrigin.HEAP,
                    AllocationFamily.MALLOC, lifetime, reason, inputAddresses.contains(address),
                    pointerFields, Map.of()));
        });

        for (Integer address : inputAddresses) {
            Objects.requireNonNull(address, "input address");
            if (!objects.containsKey(address)) {
                throw new IllegalArgumentException("input pseudo-address has no object: " + address);
            }
        }

        values.forEach((key, value) -> {
            Objects.requireNonNull(key, "scalar field key");
            Objects.requireNonNull(value, "scalar field value");
            MemoryObject object = objects.get(key.address());
            if (object == null) {
                throw new IllegalArgumentException(
                        "legacy scalar value refers to an unknown pseudo-address: " + key.address());
            }
            var scalarFields = new LinkedHashMap<>(object.scalarFields());
            scalarFields.put(key.field(), value);
            objects.put(key.address(), new MemoryObject(object.address(), object.origin(),
                    object.allocationFamily(), object.lifetime(), object.endReason(),
                    object.input(), object.pointerFields(), scalarFields));
        });
        return objects;
    }

    private static Map<String, PointerValue> variablesFrom(Map<String, Integer> env) {
        Objects.requireNonNull(env, "environment");
        var variables = new LinkedHashMap<String, PointerValue>();
        env.forEach((name, address) -> variables.put(
                Objects.requireNonNull(name, "environment variable"), legacyPointer(address)));
        return variables;
    }

    private static PointerValue legacyPointer(Integer address) {
        return address == null ? new PointerValue.NullPtr() : new PointerValue.KnownPtr(address);
    }

    private static List<String> copyConstraints(List<String> constraints) {
        Objects.requireNonNull(constraints, "constraints");
        var copy = new ArrayList<String>();
        constraints.forEach(constraint -> copy.add(
                Objects.requireNonNull(constraint, "constraint")));
        return copy;
    }
}
