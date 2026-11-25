package heapmapper.extractor;

import heapmapper.cpg.CpgMethod;
import heapmapper.cpg.CpgNode;
import heapmapper.cpg.CpgSlice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static heapmapper.extractor.EntryPointerResolutionException.Reason;

/** Resolves the unique method-parameter symbol that supplies the selected path. */
public final class EntryPointerSymbolResolver {

    public EntryPointerResolution resolve(CpgSlice slice, ExtractedCpgPath path) {
        Objects.requireNonNull(slice, "CPG slice");
        Objects.requireNonNull(path, "extracted CPG path");

        validatePathBelongsToSlice(slice, path);

        List<CpgMethod.Parameter> pointerParameters = slice.method().parameters().stream()
                .filter(parameter -> parameter.pointerDepth() > 0)
                .sorted(Comparator.comparingInt(CpgMethod.Parameter::index)
                        .thenComparing(CpgMethod.Parameter::id))
                .toList();
        if (pointerParameters.isEmpty()) {
            throw failure(Reason.NO_ENTRY_POINTER_PARAMETER,
                    "target method has no pointer parameter");
        }

        Map<String, CpgMethod.Parameter> parametersById = new LinkedHashMap<>();
        pointerParameters.forEach(parameter -> parametersById.put(parameter.id(), parameter));

        Map<String, LinkedHashMap<String, CpgNode.Symbol>> symbolsByDeclaration =
                new LinkedHashMap<>();
        for (CpgPathElement element : path.elements()) {
            for (CpgNode.Symbol symbol : symbols(element)) {
                if (parametersById.containsKey(symbol.declarationId())) {
                    symbolsByDeclaration
                            .computeIfAbsent(symbol.declarationId(), ignored -> new LinkedHashMap<>())
                            .putIfAbsent(symbol.id(), symbol);
                }
            }
        }

        if (symbolsByDeclaration.isEmpty()) {
            throw failure(Reason.ENTRY_POINTER_NOT_REFERENCED,
                    "selected path does not reference a method pointer parameter");
        }
        if (symbolsByDeclaration.size() > 1) {
            String parameterIds = String.join(", ", symbolsByDeclaration.keySet());
            throw failure(Reason.MULTIPLE_ENTRY_POINTER_ORIGINS,
                    "selected path depends on multiple pointer parameters: " + parameterIds);
        }

        String parameterId = symbolsByDeclaration.keySet().iterator().next();
        CpgMethod.Parameter parameter = parametersById.get(parameterId);
        if (parameter.pointerDepth() != 1) {
            throw failure(Reason.UNSUPPORTED_ENTRY_POINTER_DEPTH,
                    "entry parameter '" + parameter.name() + "' has pointer depth "
                            + parameter.pointerDepth());
        }

        List<CpgNode.Symbol> symbols = List.copyOf(
                symbolsByDeclaration.get(parameterId).values());
        if (symbols.size() != 1) {
            String symbolIds = symbols.stream()
                    .map(CpgNode.Symbol::id)
                    .sorted()
                    .reduce((left, right) -> left + ", " + right)
                    .orElse("");
            throw failure(Reason.AMBIGUOUS_ENTRY_SYMBOL,
                    "entry parameter '" + parameter.name()
                            + "' has multiple path symbol identities: " + symbolIds);
        }
        return new EntryPointerResolution(parameter, symbols.getFirst());
    }

    private static void validatePathBelongsToSlice(CpgSlice slice, ExtractedCpgPath path) {
        if (!slice.method().name().equals(path.target().function())) {
            throw failure(Reason.INCONSISTENT_SLICE_PATH,
                    "extracted path function does not match the CPG slice method");
        }

        Map<String, CpgNode> nodesById = new LinkedHashMap<>();
        Map<String, CpgNode.Symbol> sliceSymbols = new LinkedHashMap<>();
        for (CpgNode node : slice.nodes()) {
            nodesById.put(node.id(), node);
            for (CpgNode.Symbol symbol : symbols(node)) {
                sliceSymbols.putIfAbsent(symbol.id(), symbol);
            }
        }

        Map<String, CpgNode.Symbol> pathSymbols = new LinkedHashMap<>();
        for (CpgPathElement element : path.elements()) {
            CpgNode node = nodesById.get(element.nodeId());
            if (node == null) {
                throw failure(Reason.INCONSISTENT_SLICE_PATH,
                        "extracted path references a node outside the CPG slice: "
                                + element.nodeId());
            }
            if (!node.definitions().equals(element.definitions())
                    || !node.uses().equals(element.uses())) {
                throw failure(Reason.INCONSISTENT_SLICE_PATH,
                        "path symbols do not match CPG node " + element.nodeId());
            }
            for (CpgNode.Symbol symbol : symbols(element)) {
                CpgNode.Symbol canonical = sliceSymbols.get(symbol.id());
                if (!symbol.equals(canonical)) {
                    throw failure(Reason.INCONSISTENT_SLICE_PATH,
                            "path symbol does not match the CPG slice: " + symbol.id());
                }
                CpgNode.Symbol previous = pathSymbols.putIfAbsent(symbol.id(), symbol);
                if (previous != null && !previous.equals(symbol)) {
                    throw failure(Reason.INCONSISTENT_SLICE_PATH,
                            "path contains conflicting symbol metadata: " + symbol.id());
                }
            }
        }
    }

    private static List<CpgNode.Symbol> symbols(CpgNode node) {
        var symbols = new ArrayList<CpgNode.Symbol>(
                node.definitions().size() + node.uses().size());
        symbols.addAll(node.definitions());
        symbols.addAll(node.uses());
        return symbols;
    }

    private static List<CpgNode.Symbol> symbols(CpgPathElement element) {
        var symbols = new ArrayList<CpgNode.Symbol>(
                element.definitions().size() + element.uses().size());
        symbols.addAll(element.definitions());
        symbols.addAll(element.uses());
        return symbols;
    }

    private static EntryPointerResolutionException failure(Reason reason, String message) {
        return new EntryPointerResolutionException(reason, message);
    }
}
