package heapmapper.model;

import java.util.*;

public final class MappingResult {

    private final Map<Integer, Map<String, Integer>> memory;
    private final Map<String, Integer> env;
    private final Map<FieldKey, Integer> values;
    private final Map<Integer, String> nodeStates;
    private final Set<Integer> inputAddresses;
    private final List<String> constraints;
    private final String targetFunction;
    private final String rootVariable;
    private final StructureModel structure;
    private final ResultStatus status;
    private final ViolationKind violationKind;
    private final String diagnostic;
    private final Integer terminalOperationIndex;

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
        Objects.requireNonNull(memory, "memory");
        var memoryCopy = new HashMap<Integer, Map<String, Integer>>();
        memory.forEach((address, fields) -> memoryCopy.put(
                Objects.requireNonNull(address, "memory address"),
                copyPointerFields(fields)));
        this.memory = Collections.unmodifiableMap(memoryCopy);
        this.env = Collections.unmodifiableMap(copyEnvironment(env));
        this.values = Collections.unmodifiableMap(copyValues(values));
        this.nodeStates = Collections.unmodifiableMap(copyNodeStates(nodeStates));
        this.inputAddresses = Collections.unmodifiableSet(copyAddresses(inputAddresses));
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

    public Map<Integer, Map<String, Integer>> memory()   { return memory; }
    public Map<String, Integer>               env()      { return env; }
    public Map<FieldKey, Integer>             values()   { return values; }
    public Map<Integer, String>               nodeStates() { return nodeStates; }
    public Set<Integer>                       inputAddresses() { return inputAddresses; }
    public List<String>                       constraints()    { return constraints; }
    public String                             targetFunction() { return targetFunction; }
    public String                             rootVariable()   { return rootVariable; }
    public StructureModel                     structure()      { return structure; }
    public ResultStatus                       status()         { return status; }
    public ViolationKind                      violationKind()  { return violationKind; }
    public String                             diagnostic()     { return diagnostic; }
    public Integer                            terminalOperationIndex() { return terminalOperationIndex; }

    public Map<Integer, Map<String, Integer>> pointerLinks() {
        var result = new TreeMap<Integer, Map<String, Integer>>();
        for (int addr : inputAddresses) {
            result.put(addr, new HashMap<>(memory.getOrDefault(addr, Map.of())));
        }
        return result;
    }

    public Map<Integer, Map<String, Integer>> numericValues() {
        var grouped = new TreeMap<Integer, Map<String, Integer>>();
        for (var entry : values.entrySet()) {
            int addr = entry.getKey().address();
            if (inputAddresses.contains(addr)) {
                grouped.computeIfAbsent(addr, k -> new HashMap<>())
                       .put(entry.getKey().field(), entry.getValue());
            }
        }
        return grouped;
    }

    private static Map<String, Integer> copyPointerFields(Map<String, Integer> fields) {
        Objects.requireNonNull(fields, "memory fields");
        var copy = new HashMap<String, Integer>();
        fields.forEach((field, target) -> copy.put(
                Objects.requireNonNull(field, "memory field name"), target));
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, Integer> copyEnvironment(Map<String, Integer> env) {
        Objects.requireNonNull(env, "environment");
        var copy = new LinkedHashMap<String, Integer>();
        env.forEach((name, address) -> copy.put(
                Objects.requireNonNull(name, "environment variable"), address));
        return copy;
    }

    private static Map<FieldKey, Integer> copyValues(Map<FieldKey, Integer> values) {
        Objects.requireNonNull(values, "scalar values");
        var copy = new LinkedHashMap<FieldKey, Integer>();
        values.forEach((field, value) -> copy.put(
                Objects.requireNonNull(field, "scalar field key"),
                Objects.requireNonNull(value, "scalar field value")));
        return copy;
    }

    private static Map<Integer, String> copyNodeStates(Map<Integer, String> states) {
        Objects.requireNonNull(states, "node states");
        var copy = new HashMap<Integer, String>();
        states.forEach((address, state) -> copy.put(
                Objects.requireNonNull(address, "node-state address"),
                Objects.requireNonNull(state, "node state")));
        return copy;
    }

    private static Set<Integer> copyAddresses(Set<Integer> addresses) {
        Objects.requireNonNull(addresses, "input addresses");
        var copy = new HashSet<Integer>();
        addresses.forEach(address -> copy.add(
                Objects.requireNonNull(address, "input address")));
        return copy;
    }

    private static List<String> copyConstraints(List<String> constraints) {
        Objects.requireNonNull(constraints, "constraints");
        var copy = new ArrayList<String>();
        constraints.forEach(constraint -> copy.add(
                Objects.requireNonNull(constraint, "constraint")));
        return copy;
    }
}
