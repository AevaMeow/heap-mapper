package heapmapper.cpg;

import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A bounded, frontend-neutral CPG projection for one target point. */
public record CpgSlice(
        int schemaVersion,
        CpgTarget target,
        CpgMethod method,
        List<CpgTypeDecl> types,
        List<CpgNode> nodes,
        List<CpgEdge> edges) {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    public CpgSlice {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "unsupported CPG slice schema_version: " + schemaVersion);
        }
        Objects.requireNonNull(target, "CPG slice target");
        Objects.requireNonNull(method, "CPG slice method");
        types = copy(types, "CPG slice types");
        nodes = copy(nodes, "CPG slice nodes");
        edges = copy(edges, "CPG slice edges");

        if (!target.point().function().equals(method.name())) {
            throw new IllegalArgumentException(
                    "target function does not match slice method: "
                            + target.point().function() + " != " + method.name());
        }

        var typesById = new HashMap<String, CpgTypeDecl>();
        for (CpgTypeDecl type : types) {
            if (typesById.putIfAbsent(type.id(), type) != null) {
                throw new IllegalArgumentException("duplicate CPG type id: " + type.id());
            }
        }

        var nodeIds = new HashSet<String>();
        for (CpgNode node : nodes) {
            if (!nodeIds.add(node.id())) {
                throw new IllegalArgumentException("duplicate CPG node id: " + node.id());
            }
        }
        CpgNode targetNode = nodes.stream()
                .filter(node -> node.id().equals(target.nodeId()))
                .findFirst()
                .orElse(null);
        if (targetNode == null) {
            throw new IllegalArgumentException(
                    "target references missing CPG node: " + target.nodeId());
        }
        if (targetNode.kind() != CpgNode.Kind.TARGET) {
            throw new IllegalArgumentException(
                    "target node must have kind TARGET: " + target.nodeId());
        }
        if (!targetNode.location().equals(target.point().location())) {
            throw new IllegalArgumentException(
                    "target node location does not match target point: " + target.nodeId());
        }

        var parametersById = new HashMap<String, CpgMethod.Parameter>();
        method.parameters().forEach(parameter -> parametersById.put(parameter.id(), parameter));
        var declarationIds = new HashSet<>(parametersById.keySet());
        declarationIds.addAll(nodeIds);
        var symbols = collectSymbols(nodes, declarationIds, parametersById);
        validateNodeSemantics(nodes, symbols, typesById);

        for (CpgEdge edge : edges) {
            if (!nodeIds.contains(edge.sourceId())) {
                throw new IllegalArgumentException(
                        "edge references missing source node: " + edge.sourceId());
            }
            if (!nodeIds.contains(edge.targetId())) {
                throw new IllegalArgumentException(
                        "edge references missing target node: " + edge.targetId());
            }
            if (edge.symbolId() != null && !symbols.containsKey(edge.symbolId())) {
                throw new IllegalArgumentException(
                        "edge references missing symbol: " + edge.symbolId());
            }
        }
    }

    private static Map<String, CpgNode.Symbol> collectSymbols(
            List<CpgNode> nodes,
            HashSet<String> declarationIds,
            Map<String, CpgMethod.Parameter> parameters) {
        var symbols = new HashMap<String, CpgNode.Symbol>();
        for (CpgNode node : nodes) {
            for (CpgNode.Symbol symbol : concat(node.definitions(), node.uses())) {
                if (!declarationIds.contains(symbol.declarationId())) {
                    throw new IllegalArgumentException(
                            "symbol references missing declaration: " + symbol.declarationId());
                }
                CpgMethod.Parameter parameter = parameters.get(symbol.declarationId());
                if (parameter != null
                        && (!parameter.name().equals(symbol.name())
                                || !parameter.typeId().equals(symbol.typeId())
                                || parameter.pointerDepth() != symbol.pointerDepth())) {
                    throw new IllegalArgumentException(
                            "symbol does not match parameter declaration: " + symbol.id());
                }
                CpgNode.Symbol previous = symbols.putIfAbsent(symbol.id(), symbol);
                if (previous != null && !previous.equals(symbol)) {
                    throw new IllegalArgumentException(
                            "conflicting CPG symbol identity: " + symbol.id());
                }
            }
        }
        return symbols;
    }

    private static List<CpgNode.Symbol> concat(
            List<CpgNode.Symbol> first,
            List<CpgNode.Symbol> second) {
        var result = new java.util.ArrayList<CpgNode.Symbol>(first.size() + second.size());
        result.addAll(first);
        result.addAll(second);
        return result;
    }

    private static void validateNodeSemantics(
            List<CpgNode> nodes,
            Map<String, CpgNode.Symbol> symbols,
            Map<String, CpgTypeDecl> types) {
        for (CpgNode node : nodes) {
            for (CpgNode.FieldAccess access : node.fieldAccesses()) {
                requireSymbol(symbols, access.baseSymbolId(), "field access");
                requireField(types, access.ownerTypeId(), access.fieldName());
            }
            if (node.call() != null) {
                for (String argument : node.call().argumentSymbolIds()) {
                    requireSymbol(symbols, argument, "call argument");
                }
            }
            validateExpression(node.expression(), symbols, types);
        }
    }

    private static void validateExpression(
            CpgExpression expression,
            Map<String, CpgNode.Symbol> symbols,
            Map<String, CpgTypeDecl> types) {
        if (expression == null) return;
        switch (expression) {
            case CpgExpression.SymbolRef(var symbolId) ->
                    requireSymbol(symbols, symbolId, "expression");
            case CpgExpression.FieldRef(
                    var baseSymbolId,
                    var fieldName,
                    var ownerTypeId,
                    var ignored) -> {
                requireSymbol(symbols, baseSymbolId, "field expression");
                requireField(types, ownerTypeId, fieldName);
            }
            case CpgExpression.AddressOf(var symbolId) ->
                    requireSymbol(symbols, symbolId, "address-of expression");
            case CpgExpression.Binary(var ignored, var left, var right) -> {
                validateExpression(left, symbols, types);
                validateExpression(right, symbols, types);
            }
            case CpgExpression.NullLiteral ignored -> {}
            case CpgExpression.IntegerLiteral ignored -> {}
        }
    }

    private static void requireSymbol(
            Map<String, CpgNode.Symbol> symbols,
            String symbolId,
            String owner) {
        if (!symbols.containsKey(symbolId)) {
            throw new IllegalArgumentException(
                    owner + " references missing symbol: " + symbolId);
        }
    }

    private static void requireField(
            Map<String, CpgTypeDecl> types,
            String typeId,
            String fieldName) {
        CpgTypeDecl type = types.get(typeId);
        if (type == null) {
            throw new IllegalArgumentException(
                    "field access references missing owner type: " + typeId);
        }
        boolean present = type.fields().stream().anyMatch(field -> field.name().equals(fieldName));
        if (!present) {
            throw new IllegalArgumentException(
                    "type " + typeId + " has no field '" + fieldName + "'");
        }
    }

    private static <T> List<T> copy(List<T> values, String label) {
        Objects.requireNonNull(values, label);
        return List.copyOf(values);
    }
}
