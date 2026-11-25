package heapmapper.cpg;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** A versioned, method-wide graph of pointer values and dynamic-object operations. */
public record OperationFlowGraph(
        int schemaVersion,
        String sourceFile,
        Method method,
        List<Symbol> symbols,
        List<Definition> definitions,
        List<Operation> operations,
        List<CfgEdge> cfgEdges) {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    public OperationFlowGraph {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "unsupported operation flow graph schema_version: " + schemaVersion);
        }
        sourceFile = requireText(sourceFile, "operation flow source file");
        Objects.requireNonNull(method, "operation flow method");
        symbols = sortedCopy(symbols, Comparator.comparing(Symbol::id), "operation flow symbols");
        definitions = sortedCopy(
                definitions, Comparator.comparing(Definition::id), "operation flow definitions");
        operations = sortedCopy(operations, operationComparator(), "operation flow operations");
        cfgEdges = sortedCopy(cfgEdges, Comparator
                .comparing(CfgEdge::sourceId)
                .thenComparing(CfgEdge::targetId)
                .thenComparing(CfgEdge::branch), "operation flow CFG edges");

        Map<String, Symbol> symbolsById = uniqueById(symbols, Symbol::id, "symbol");
        Map<String, Definition> definitionsById =
                uniqueById(definitions, Definition::id, "definition");
        Map<String, Operation> operationsById =
                uniqueById(operations, Operation::id, "operation");

        for (Definition definition : definitions) {
            requireReference(symbolsById, definition.symbolId(), "definition symbol");
            for (String sourceId : definition.sourceDefinitionIds()) {
                Definition source = requireReference(
                        definitionsById, sourceId, "source definition");
                if (source.symbolId().equals(definition.symbolId())
                        && source.id().equals(definition.id())) {
                    throw new IllegalArgumentException(
                            "definition must not reference itself: " + definition.id());
                }
            }
            if (definition.producerOperationId() != null) {
                requireReference(
                        operationsById,
                        definition.producerOperationId(),
                        "definition producer operation");
            }
        }

        for (Operation operation : operations) {
            if (operation.operandSymbolId() != null) {
                requireReference(symbolsById, operation.operandSymbolId(), "operand symbol");
            }
            if (operation.definedSymbolId() != null) {
                requireReference(symbolsById, operation.definedSymbolId(), "defined symbol");
            }
            for (String definitionId : operation.reachingDefinitionIds()) {
                Definition definition = requireReference(
                        definitionsById, definitionId, "reaching definition");
                if (!definition.symbolId().equals(operation.operandSymbolId())) {
                    throw new IllegalArgumentException(
                            "reaching definition symbol does not match operation operand: "
                                    + operation.id());
                }
            }
            if (operation.producedDefinitionId() != null) {
                Definition definition = requireReference(
                        definitionsById,
                        operation.producedDefinitionId(),
                        "produced definition");
                if (!definition.symbolId().equals(operation.definedSymbolId())
                        || !operation.id().equals(definition.producerOperationId())) {
                    throw new IllegalArgumentException(
                            "produced definition does not match assignment operation: "
                                    + operation.id());
                }
            }
        }

        Set<String> cfgNodeIds = new HashSet<>(operationsById.keySet());
        cfgNodeIds.add(method.entryId());
        cfgNodeIds.add(method.exitId());
        var uniqueEdges = new HashSet<CfgEdge>();
        for (CfgEdge edge : cfgEdges) {
            if (!cfgNodeIds.contains(edge.sourceId()) || !cfgNodeIds.contains(edge.targetId())) {
                throw new IllegalArgumentException(
                        "CFG edge references an unknown node: " + edge);
            }
            if (!uniqueEdges.add(edge)) {
                throw new IllegalArgumentException("duplicate operation flow CFG edge: " + edge);
            }
        }
        Map<String, List<String>> outgoing = new HashMap<>();
        for (CfgEdge edge : cfgEdges) {
            outgoing.computeIfAbsent(edge.sourceId(), ignored -> new ArrayList<>())
                    .add(edge.targetId());
        }
        Set<String> entryReachableIds = reachableFrom(method.entryId(), outgoing);
        for (Operation operation : operations) {
            if (operation.entryReachable() != entryReachableIds.contains(operation.id())) {
                throw new IllegalArgumentException(
                        "operation entry_reachable disagrees with CFG: " + operation.id());
            }
        }
    }

    public record Method(
            String id,
            String name,
            String fullName,
            SourceLocation location,
            String entryId,
            String exitId) {

        public Method {
            id = requireText(id, "operation flow method id");
            name = requireText(name, "operation flow method name");
            fullName = requireText(fullName, "operation flow method full name");
            Objects.requireNonNull(location, "operation flow method location");
            entryId = requireText(entryId, "operation flow entry id");
            exitId = requireText(exitId, "operation flow exit id");
            if (entryId.equals(exitId)) {
                throw new IllegalArgumentException("operation flow entry and exit must differ");
            }
        }
    }

    public record Symbol(
            String id,
            String declarationCpgId,
            Kind kind,
            String name,
            String typeName,
            int pointerDepth,
            SourceLocation location) {

        public enum Kind {
            PARAMETER,
            LOCAL
        }

        public Symbol {
            id = requireText(id, "operation flow symbol id");
            declarationCpgId = requireText(
                    declarationCpgId, "operation flow symbol declaration CPG id");
            Objects.requireNonNull(kind, "operation flow symbol kind");
            name = requireText(name, "operation flow symbol name");
            typeName = requireText(typeName, "operation flow symbol type name");
            if (pointerDepth < 1) {
                throw new IllegalArgumentException(
                        "operation flow symbol pointer depth must be positive");
            }
            Objects.requireNonNull(location, "operation flow symbol location");
        }
    }

    public record Definition(
            String id,
            String definitionCpgId,
            String symbolId,
            Origin origin,
            List<String> sourceDefinitionIds,
            String producerOperationId) {

        public enum Origin {
            PARAMETER_INPUT,
            ALIAS,
            FIELD_READ,
            NULL,
            UNKNOWN
        }

        public Definition {
            id = requireText(id, "operation flow definition id");
            definitionCpgId = requireText(
                    definitionCpgId, "operation flow definition CPG id");
            symbolId = requireText(symbolId, "operation flow definition symbol id");
            Objects.requireNonNull(origin, "operation flow definition origin");
            sourceDefinitionIds = textList(
                    sourceDefinitionIds, "operation flow source definition ids");
            if (producerOperationId != null) {
                producerOperationId = requireText(
                        producerOperationId, "operation flow definition producer operation id");
            }
            if (origin == Origin.ALIAS && sourceDefinitionIds.isEmpty()) {
                throw new IllegalArgumentException("alias definition requires a source definition");
            }
            if (origin != Origin.ALIAS && !sourceDefinitionIds.isEmpty()) {
                throw new IllegalArgumentException(
                        origin + " definition must not have source definitions");
            }
            if (origin == Origin.PARAMETER_INPUT && producerOperationId != null) {
                throw new IllegalArgumentException(
                        "parameter input definition must not have a producer operation");
            }
        }
    }

    public record Operation(
            String id,
            String cpgNodeId,
            Kind kind,
            Support support,
            String code,
            SourceLocation location,
            boolean entryReachable,
            String operandSymbolId,
            List<String> reachingDefinitionIds,
            String fieldName,
            String definedSymbolId,
            String producedDefinitionId,
            String reason) {

        public enum Kind {
            FIELD_READ,
            FREE,
            POINTER_ASSIGNMENT,
            UNSUPPORTED
        }

        public enum Support {
            SUPPORTED,
            UNSUPPORTED
        }

        public Operation {
            id = requireText(id, "operation flow operation id");
            cpgNodeId = requireText(cpgNodeId, "operation flow operation CPG node id");
            Objects.requireNonNull(kind, "operation flow operation kind");
            Objects.requireNonNull(support, "operation flow operation support");
            Objects.requireNonNull(code, "operation flow operation code");
            Objects.requireNonNull(location, "operation flow operation location");
            reachingDefinitionIds = textList(
                    reachingDefinitionIds, "operation reaching definition ids");
            if (operandSymbolId != null) {
                operandSymbolId = requireText(operandSymbolId, "operation operand symbol id");
            }
            if (fieldName != null) {
                fieldName = requireText(fieldName, "operation field name");
            }
            if (definedSymbolId != null) {
                definedSymbolId = requireText(definedSymbolId, "operation defined symbol id");
            }
            if (producedDefinitionId != null) {
                producedDefinitionId = requireText(
                        producedDefinitionId, "operation produced definition id");
            }
            if (reason != null) reason = requireText(reason, "operation support reason");

            if (support == Support.SUPPORTED
                    && (kind == Kind.FIELD_READ || kind == Kind.FREE)
                    && operandSymbolId == null) {
                throw new IllegalArgumentException(kind + " operation requires an operand symbol");
            }
            if (kind == Kind.FIELD_READ && support == Support.SUPPORTED && fieldName == null) {
                throw new IllegalArgumentException("FIELD_READ operation requires a field name");
            }
            if (kind != Kind.FIELD_READ && fieldName != null) {
                throw new IllegalArgumentException(kind + " operation must not have a field name");
            }
            if (kind == Kind.POINTER_ASSIGNMENT
                    && (definedSymbolId == null || producedDefinitionId == null)) {
                throw new IllegalArgumentException(
                        "POINTER_ASSIGNMENT requires a symbol and produced definition");
            }
            if (kind != Kind.POINTER_ASSIGNMENT
                    && (definedSymbolId != null || producedDefinitionId != null)) {
                throw new IllegalArgumentException(
                        kind + " operation must not define a pointer value");
            }
            if ((support == Support.UNSUPPORTED || kind == Kind.UNSUPPORTED) && reason == null) {
                throw new IllegalArgumentException("unsupported operation requires a reason");
            }
            if (support == Support.SUPPORTED && kind != Kind.UNSUPPORTED && reason != null) {
                throw new IllegalArgumentException("supported operation must not have a reason");
            }
        }

        public TargetPoint target(String function) {
            return new TargetPoint(function, location);
        }
    }

    public record CfgEdge(String sourceId, String targetId, CpgEdge.BranchPolarity branch) {

        public CfgEdge {
            sourceId = requireText(sourceId, "operation CFG edge source id");
            targetId = requireText(targetId, "operation CFG edge target id");
            Objects.requireNonNull(branch, "operation CFG edge branch");
        }
    }

    private static Comparator<Operation> operationComparator() {
        return Comparator
                .comparing((Operation operation) -> operation.location().file())
                .thenComparingInt(operation -> operation.location().line())
                .thenComparingInt(operation -> operation.location().column() == null
                        ? Integer.MAX_VALUE
                        : operation.location().column())
                .thenComparing(Operation::kind)
                .thenComparing(Operation::id);
    }

    private static <T> List<T> sortedCopy(
            List<T> values, Comparator<? super T> comparator, String label) {
        Objects.requireNonNull(values, label);
        var result = new ArrayList<>(List.copyOf(values));
        result.sort(comparator);
        return List.copyOf(result);
    }

    private static List<String> textList(List<String> values, String label) {
        Objects.requireNonNull(values, label);
        var unique = new HashSet<String>();
        var result = new ArrayList<String>();
        for (String value : values) {
            String text = requireText(value, label + " entry");
            if (!unique.add(text)) {
                throw new IllegalArgumentException("duplicate " + label + ": " + text);
            }
            result.add(text);
        }
        result.sort(String::compareTo);
        return List.copyOf(result);
    }

    private static <T> Map<String, T> uniqueById(
            List<T> values,
            java.util.function.Function<T, String> idFunction,
            String label) {
        var result = new HashMap<String, T>();
        for (T value : values) {
            String id = idFunction.apply(value);
            if (result.put(id, value) != null) {
                throw new IllegalArgumentException("duplicate operation flow " + label + " id: " + id);
            }
        }
        return result;
    }

    private static <T> T requireReference(Map<String, T> values, String id, String label) {
        T value = values.get(id);
        if (value == null) {
            throw new IllegalArgumentException(label + " references an unknown id: " + id);
        }
        return value;
    }

    private static Set<String> reachableFrom(
            String start, Map<String, List<String>> outgoing) {
        var pending = new java.util.ArrayDeque<String>();
        var visited = new HashSet<String>();
        pending.add(start);
        while (!pending.isEmpty()) {
            String current = pending.removeFirst();
            if (!visited.add(current)) continue;
            pending.addAll(outgoing.getOrDefault(current, List.of()));
        }
        return visited;
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.strip();
    }
}
