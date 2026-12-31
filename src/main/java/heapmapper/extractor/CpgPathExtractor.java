package heapmapper.extractor;

import heapmapper.cpg.CpgEdge;
import heapmapper.cpg.CpgExpression;
import heapmapper.cpg.CpgNode;
import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.DeclarationFacts;
import heapmapper.cpg.SourceLocation;
import heapmapper.cpg.TargetPoint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static heapmapper.extractor.UnsupportedCpgPathException.Reason;

/** Selects and preserves one acyclic intraprocedural CPG path to a target point. */
public final class CpgPathExtractor {

    public ExtractedCpgPath extract(CpgSlice slice) {
        Objects.requireNonNull(slice, "CPG slice");
        return extract(slice, slice.target().point());
    }

    public ExtractedCpgPath extract(CpgSlice slice, TargetPoint requestedTarget) {
        return extract(slice, requestedTarget, DeclarationFacts.NONE);
    }

    public ExtractedCpgPath extract(CpgSlice slice, DeclarationFacts declarationFacts) {
        return extract(slice, slice.target().point(), declarationFacts);
    }

    public ExtractedCpgPath extract(
            CpgSlice slice,
            TargetPoint requestedTarget,
            DeclarationFacts declarationFacts) {
        Objects.requireNonNull(slice, "CPG slice");
        Objects.requireNonNull(requestedTarget, "target point");
        Objects.requireNonNull(declarationFacts, "declaration facts");

        Map<String, CpgNode> nodes = slice.nodes().stream()
                .collect(Collectors.toMap(CpgNode::id, Function.identity()));
        CpgNode target = resolveTarget(slice, requestedTarget, nodes);
        List<CpgEdge> cfgEdges = slice.edges().stream()
                .filter(edge -> edge.kind() == CpgEdge.Kind.CFG)
                .toList();

        Set<String> pathNodeIds = cfgAncestors(target.id(), cfgEdges);
        pathNodeIds.add(target.id());
        rejectCycles(pathNodeIds, cfgEdges);
        List<String> orderedIds = uniqueCfgPath(target.id(), pathNodeIds, cfgEdges, nodes);
        rejectExternalProducers(slice, orderedIds, nodes);

        Map<String, CpgPathElement.BranchPolarity> predicateBranches =
                resolvePredicateBranches(orderedIds, target.id(), slice.edges(), nodes);
        var dataDependencies = extractDataDependencies(slice.edges(), orderedIds, nodes);
        var controlDependencies = extractControlDependencies(
                slice.edges(), orderedIds, predicateBranches);

        Map<String, List<String>> incomingData = dataDependencies.stream().collect(
                Collectors.groupingBy(
                        ExtractedCpgPath.DataDependency::consumerId,
                        Collectors.mapping(
                                ExtractedCpgPath.DataDependency::producerId,
                                Collectors.toList())));
        Map<String, List<String>> incomingControl = transitiveControllers(
                orderedIds, controlDependencies);

        var elements = new ArrayList<CpgPathElement>();
        for (String id : orderedIds) {
            CpgNode node = nodes.get(id);
            boolean isTarget = id.equals(target.id());
            CpgPathElement.Kind kind = classify(node, isTarget);
            CpgPathElement.BranchPolarity branch = predicateBranches.getOrDefault(
                    id, CpgPathElement.BranchPolarity.UNCONDITIONAL);
            elements.add(new CpgPathElement(
                    id,
                    kind,
                    category(kind),
                    node.expression(),
                    node.call(),
                    node.definitions(),
                    node.uses(),
                    node.fieldAccesses(),
                    branch,
                    distinct(incomingData.getOrDefault(id, List.of())),
                    distinct(incomingControl.getOrDefault(id, List.of())),
                    new CpgPathProvenance(
                            slice.method().name(),
                            node.location(),
                            List.of(node.id()),
                            node.code())));
        }

        CpgPathElement targetElement = elements.getLast();
        return new ExtractedCpgPath(
                requestedTarget,
                targetElement,
                elements,
                dataDependencies,
                controlDependencies,
                declarations(slice, declarationFacts));
    }

    private static Map<String, ExtractedCpgPath.Declaration> declarations(
            CpgSlice slice, DeclarationFacts facts) {
        var declarations = new LinkedHashMap<String, ExtractedCpgPath.Declaration>();
        slice.nodes().stream()
                .filter(node -> node.kind() == CpgNode.Kind.LOCAL)
                .forEach(node -> node.definitions().forEach(symbol -> {
                    DeclarationFacts.Declaration fact = fact(facts, slice, symbol, node);
                    declarations.put(symbol.id(), new ExtractedCpgPath.Declaration(
                            node.location(),
                            fact == null ? hasInitializer(slice, symbol) : fact.initialized(),
                            storage(fact),
                            fact == null || fact.addressTaken()));
                }));
        return declarations;
    }

    private static DeclarationFacts.Declaration fact(
            DeclarationFacts facts,
            CpgSlice slice,
            CpgNode.Symbol declared,
            CpgNode local) {
        if (local.location().line() < 1) return null;
        var match = facts.match(slice.method().name(), declared.name(),
                local.location().line(), local.location().column());
        return match.found() ? match.declaration() : null;
    }

    private static ExtractedCpgPath.Declaration.Storage storage(DeclarationFacts.Declaration fact) {
        if (fact == null) return ExtractedCpgPath.Declaration.Storage.UNKNOWN;
        return switch (fact.storage()) {
            case AUTOMATIC -> ExtractedCpgPath.Declaration.Storage.AUTOMATIC;
            case STATIC -> ExtractedCpgPath.Declaration.Storage.STATIC;
            default -> ExtractedCpgPath.Declaration.Storage.UNKNOWN;
        };
    }

    private static boolean hasInitializer(CpgSlice slice, CpgNode.Symbol declared) {
        return slice.nodes().stream()
                .filter(node -> node.kind() != CpgNode.Kind.LOCAL)
                .anyMatch(node -> node.definitions().stream().anyMatch(symbol ->
                        symbol.id().equals(declared.id())
                                && ExtractedCpgPath.Declaration.initializes(symbol, node.location())));
    }

    private static CpgNode resolveTarget(
            CpgSlice slice,
            TargetPoint requested,
            Map<String, CpgNode> nodes) {
        if (!requested.function().equals(slice.method().name())) {
            throw unsupported(Reason.TARGET_NOT_FOUND,
                    "target function is not present in the CPG slice: " + requested.function());
        }
        if (requested.equals(slice.target().point())) {
            CpgNode importedTarget = nodes.get(slice.target().nodeId());
            if (importedTarget != null && importedTarget.kind() == CpgNode.Kind.TARGET
                    && importedTarget.location().equals(requested.location())) {
                return importedTarget;
            }
            // CpgSlice validation normally makes this branch unreachable.
        }

        List<CpgNode> candidates = slice.nodes().stream()
                .filter(CpgPathExtractor::isTargetCandidate)
                .filter(node -> matches(requested.location(), node.location()))
                .toList();
        if (candidates.isEmpty()) {
            throw unsupported(Reason.TARGET_NOT_FOUND,
                    "no target expression at " + requested.location());
        }
        if (candidates.size() > 1) {
            throw unsupported(Reason.AMBIGUOUS_TARGET,
                    "multiple target expressions at " + requested.location());
        }
        return candidates.getFirst();
    }

    private static boolean matches(SourceLocation requested, SourceLocation actual) {
        return requested.file().equals(actual.file())
                && requested.line() == actual.line()
                && (requested.column() == null || requested.column().equals(actual.column()));
    }

    private static boolean isTargetCandidate(CpgNode node) {
        return node.expression() != null || node.call() != null;
    }

    private static Set<String> cfgAncestors(String targetId, List<CpgEdge> cfgEdges) {
        Map<String, List<String>> incoming = cfgEdges.stream().collect(Collectors.groupingBy(
                CpgEdge::targetId,
                Collectors.mapping(CpgEdge::sourceId, Collectors.toList())));
        var ancestors = new LinkedHashSet<String>();
        var pending = new ArrayList<String>();
        pending.add(targetId);
        while (!pending.isEmpty()) {
            String current = pending.removeLast();
            for (String predecessor : incoming.getOrDefault(current, List.of())) {
                if (ancestors.add(predecessor)) pending.add(predecessor);
            }
        }
        return ancestors;
    }

    private static void rejectCycles(Set<String> pathIds, List<CpgEdge> cfgEdges) {
        Map<String, List<String>> outgoing = adjacency(cfgEdges, pathIds);
        var visiting = new HashSet<String>();
        var visited = new HashSet<String>();
        for (String id : pathIds) {
            if (hasCycle(id, outgoing, visiting, visited)) {
                throw unsupported(Reason.LOOPS_UNSUPPORTED,
                        "target-relevant CFG contains a cycle");
            }
        }
    }

    private static boolean hasCycle(
            String current,
            Map<String, List<String>> outgoing,
            Set<String> visiting,
            Set<String> visited) {
        if (visiting.contains(current)) return true;
        if (!visited.add(current)) return false;
        visiting.add(current);
        for (String next : outgoing.getOrDefault(current, List.of())) {
            if (hasCycle(next, outgoing, visiting, visited)) return true;
        }
        visiting.remove(current);
        return false;
    }

    private static List<String> uniqueCfgPath(
            String targetId,
            Set<String> pathIds,
            List<CpgEdge> cfgEdges,
            Map<String, CpgNode> nodes) {
        Set<String> executable = pathIds.stream()
                .filter(id -> isExecutable(nodes.get(id)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        executable.add(targetId);
        Map<String, List<String>> incoming = cfgEdges.stream()
                .filter(edge -> executable.contains(edge.sourceId())
                        && executable.contains(edge.targetId()))
                .collect(Collectors.groupingBy(
                        CpgEdge::targetId,
                        Collectors.mapping(CpgEdge::sourceId, Collectors.toList())));
        List<String> roots = executable.stream()
                .filter(id -> incoming.getOrDefault(id, List.of()).isEmpty())
                .toList();
        if (roots.size() != 1) {
            throw unsupported(Reason.AMBIGUOUS_CFG_PATH,
                    "target-relevant CFG has " + roots.size() + " possible entries");
        }

        Map<String, List<String>> outgoing = adjacency(cfgEdges, executable);
        var paths = new ArrayList<List<String>>();
        enumeratePaths(roots.getFirst(), targetId, outgoing, new ArrayList<>(), paths);
        if (paths.size() != 1) {
            throw unsupported(Reason.AMBIGUOUS_CFG_PATH,
                    "target-relevant CFG has " + paths.size() + " execution paths");
        }
        return paths.getFirst();
    }

    private static void enumeratePaths(
            String current,
            String target,
            Map<String, List<String>> outgoing,
            List<String> prefix,
            List<List<String>> paths) {
        if (paths.size() > 1) return;
        prefix.add(current);
        if (current.equals(target)) {
            paths.add(List.copyOf(prefix));
        } else {
            for (String next : outgoing.getOrDefault(current, List.of())) {
                enumeratePaths(next, target, outgoing, prefix, paths);
            }
        }
        prefix.removeLast();
    }

    private static Map<String, List<String>> adjacency(
            List<CpgEdge> edges,
            Set<String> included) {
        return edges.stream()
                .filter(edge -> included.contains(edge.sourceId())
                        && included.contains(edge.targetId()))
                .collect(Collectors.groupingBy(
                        CpgEdge::sourceId,
                        Collectors.mapping(CpgEdge::targetId, Collectors.toList())));
    }

    private static boolean isExecutable(CpgNode node) {
        return node != null && node.kind() != CpgNode.Kind.PARAMETER
                && node.kind() != CpgNode.Kind.LOCAL;
    }

    private static void rejectExternalProducers(
            CpgSlice slice,
            List<String> path,
            Map<String, CpgNode> nodes) {
        Set<String> pathIds = Set.copyOf(path);
        for (CpgEdge edge : slice.edges()) {
            if (edge.kind() != CpgEdge.Kind.DATA || !pathIds.contains(edge.targetId())) continue;
            CpgNode producer = nodes.get(edge.sourceId());
            if (pathIds.contains(edge.sourceId())
                    || producer.kind() == CpgNode.Kind.PARAMETER
                    || producer.kind() == CpgNode.Kind.LOCAL) {
                continue;
            }
            throw unsupported(Reason.INTERPROCEDURAL_FLOW,
                    "data producer is outside the intraprocedural CFG path: " + producer.id());
        }
    }

    private static Map<String, CpgPathElement.BranchPolarity> resolvePredicateBranches(
            List<String> orderedIds,
            String targetId,
            List<CpgEdge> edges,
            Map<String, CpgNode> nodes) {
        var result = new HashMap<String, CpgPathElement.BranchPolarity>();
        for (int index = 0; index < orderedIds.size(); index++) {
            String id = orderedIds.get(index);
            CpgNode node = nodes.get(id);
            if (node.kind() != CpgNode.Kind.CONTROL) continue;
            if (index + 1 >= orderedIds.size()) {
                throw unsupported(Reason.UNKNOWN_BRANCH_POLARITY,
                        "control predicate has no selected CFG successor: " + id);
            }
            String successor = orderedIds.get(index + 1);
            List<CpgEdge.BranchPolarity> cfgBranches = edges.stream()
                    .filter(edge -> edge.kind() == CpgEdge.Kind.CFG)
                    .filter(edge -> edge.sourceId().equals(id)
                            && edge.targetId().equals(successor))
                    .map(CpgEdge::branch)
                    .distinct()
                    .toList();
            CpgPathElement.BranchPolarity branch = conditionalBranch(cfgBranches, id);

            List<CpgEdge.BranchPolarity> controls = edges.stream()
                    .filter(edge -> edge.kind() == CpgEdge.Kind.CONTROL)
                    .filter(edge -> edge.sourceId().equals(id))
                    .filter(edge -> orderedIds.contains(edge.targetId())
                            || edge.targetId().equals(targetId))
                    .map(CpgEdge::branch)
                    .filter(value -> value == CpgEdge.BranchPolarity.TRUE
                            || value == CpgEdge.BranchPolarity.FALSE)
                    .distinct()
                    .toList();
            if (!controls.isEmpty()
                    && (controls.size() != 1 || toPathBranch(controls.getFirst()) != branch)) {
                throw unsupported(Reason.AMBIGUOUS_CFG_PATH,
                        "CFG and control dependencies disagree for predicate " + id);
            }
            result.put(id, branch);
        }
        return result;
    }

    private static CpgPathElement.BranchPolarity conditionalBranch(
            List<CpgEdge.BranchPolarity> branches,
            String predicateId) {
        List<CpgEdge.BranchPolarity> conditional = branches.stream()
                .filter(value -> value == CpgEdge.BranchPolarity.TRUE
                        || value == CpgEdge.BranchPolarity.FALSE)
                .distinct()
                .toList();
        if (conditional.size() != 1) {
            throw unsupported(Reason.UNKNOWN_BRANCH_POLARITY,
                    "selected CFG successor has no unique branch polarity for " + predicateId);
        }
        return toPathBranch(conditional.getFirst());
    }

    private static CpgPathElement.BranchPolarity toPathBranch(
            CpgEdge.BranchPolarity branch) {
        return branch == CpgEdge.BranchPolarity.TRUE
                ? CpgPathElement.BranchPolarity.TRUE
                : CpgPathElement.BranchPolarity.FALSE;
    }

    private static List<ExtractedCpgPath.DataDependency> extractDataDependencies(
            List<CpgEdge> edges,
            List<String> path,
            Map<String, CpgNode> nodes) {
        Set<String> consumers = Set.copyOf(path);
        return edges.stream()
                .filter(edge -> edge.kind() == CpgEdge.Kind.DATA)
                .filter(edge -> consumers.contains(edge.targetId()))
                .map(edge -> {
                    CpgNode producer = nodes.get(edge.sourceId());
                    CpgNode consumer = nodes.get(edge.targetId());
                    boolean produced = producer.definitions().stream()
                                    .anyMatch(symbol -> symbol.id().equals(edge.symbolId()))
                            || producer.fieldAccesses().stream().anyMatch(access ->
                                    access.access() == CpgNode.AccessKind.WRITE
                                            && access.baseSymbolId().equals(edge.symbolId()));
                    boolean consumed = consumer.uses().stream()
                                    .anyMatch(symbol -> symbol.id().equals(edge.symbolId()))
                            || consumer.fieldAccesses().stream().anyMatch(access ->
                                    access.baseSymbolId().equals(edge.symbolId()));
                    if (!produced || !consumed) {
                        throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                                "invalid DATA dependency " + edge.sourceId() + " -> "
                                        + edge.targetId() + " for " + edge.symbolId());
                    }
                    return new ExtractedCpgPath.DataDependency(
                            edge.sourceId(), edge.targetId(), edge.symbolId());
                })
                .distinct()
                .toList();
    }

    private static List<ExtractedCpgPath.ControlDependency> extractControlDependencies(
            List<CpgEdge> edges,
            List<String> path,
            Map<String, CpgPathElement.BranchPolarity> predicateBranches) {
        Set<String> pathIds = Set.copyOf(path);
        return edges.stream()
                .filter(edge -> edge.kind() == CpgEdge.Kind.CONTROL)
                .filter(edge -> pathIds.contains(edge.sourceId())
                        && pathIds.contains(edge.targetId()))
                .map(edge -> {
                    CpgPathElement.BranchPolarity required =
                            predicateBranches.get(edge.sourceId());
                    if (required == null) {
                        throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                                "CONTROL dependency source is not a predicate: "
                                        + edge.sourceId());
                    }
                    CpgPathElement.BranchPolarity exported =
                            toRequiredBranch(edge.branch(), edge.sourceId());
                    if (exported != required) {
                        throw unsupported(Reason.AMBIGUOUS_CFG_PATH,
                                "CONTROL dependency disagrees with selected CFG branch: "
                                        + edge.sourceId());
                    }
                    return new ExtractedCpgPath.ControlDependency(
                            edge.sourceId(), edge.targetId(), required);
                })
                .distinct()
                .toList();
    }

    private static Map<String, List<String>> transitiveControllers(
            List<String> orderedIds,
            List<ExtractedCpgPath.ControlDependency> dependencies) {
        Map<String, List<String>> direct = dependencies.stream().collect(
                Collectors.groupingBy(
                        ExtractedCpgPath.ControlDependency::controlledId,
                        Collectors.mapping(
                                ExtractedCpgPath.ControlDependency::predicateId,
                                Collectors.toList())));
        var result = new HashMap<String, List<String>>();
        for (String controlled : orderedIds) {
            var all = new LinkedHashSet<String>();
            collectControllers(controlled, direct, all);
            List<String> inPathOrder = orderedIds.stream().filter(all::contains).toList();
            result.put(controlled, inPathOrder);
        }
        return result;
    }

    private static void collectControllers(
            String controlled,
            Map<String, List<String>> direct,
            Set<String> result) {
        for (String predicate : direct.getOrDefault(controlled, List.of())) {
            if (result.add(predicate)) collectControllers(predicate, direct, result);
        }
    }

    private static CpgPathElement.BranchPolarity toRequiredBranch(
            CpgEdge.BranchPolarity branch,
            String predicateId) {
        if (branch == CpgEdge.BranchPolarity.TRUE) {
            return CpgPathElement.BranchPolarity.TRUE;
        }
        if (branch == CpgEdge.BranchPolarity.FALSE) {
            return CpgPathElement.BranchPolarity.FALSE;
        }
        throw unsupported(Reason.UNKNOWN_BRANCH_POLARITY,
                "control dependency has unknown branch polarity for " + predicateId);
    }

    private static CpgPathElement.Kind classify(CpgNode node, boolean target) {
        if (target) {
            if (!(node.expression() instanceof CpgExpression.FieldRef) && node.call() == null) {
                throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                        "unsupported target operation: " + node.id());
            }
            return CpgPathElement.Kind.TARGET;
        }
        return switch (node.kind()) {
            case CONTROL -> {
                if (!(node.expression() instanceof CpgExpression.Binary binary)
                        || (binary.operator() != CpgExpression.BinaryOperator.EQUALS
                                && binary.operator()
                                        != CpgExpression.BinaryOperator.NOT_EQUALS)) {
                    throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                            "unsupported control predicate: " + node.id());
                }
                yield CpgPathElement.Kind.CONTROL_PREDICATE;
            }
            case ASSIGNMENT -> assignmentKind(node);
            case FIELD_READ -> {
                if (!(node.expression() instanceof CpgExpression.FieldRef)) {
                    throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                            "field read has no structured field expression: " + node.id());
                }
                yield CpgPathElement.Kind.FIELD_READ;
            }
            case FIELD_WRITE -> {
                if (!(node.expression() instanceof CpgExpression.Binary binary)
                        || binary.operator() != CpgExpression.BinaryOperator.ASSIGN
                        || !(binary.left() instanceof CpgExpression.FieldRef)) {
                    throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                            "field write has no structured field assignment: " + node.id());
                }
                yield CpgPathElement.Kind.FIELD_WRITE;
            }
            case ALLOCATION -> {
                requireCall(node, CpgNode.CallKind.MALLOC, Set.of("malloc", "calloc"));
                if (node.definitions().size() != 1
                        || node.definitions().getFirst().pointerDepth() == 0) {
                    throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                            "allocation requires one pointer destination: " + node.id());
                }
                yield CpgPathElement.Kind.ALLOCATION;
            }
            case DEALLOCATION -> {
                requireCall(node, CpgNode.CallKind.FREE, Set.of("free"));
                if (node.call().argumentSymbolIds().size() != 1) {
                    throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                            "free requires one direct symbol argument: " + node.id());
                }
                yield CpgPathElement.Kind.DEALLOCATION;
            }
            case CALL -> {
                requireCall(node, CpgNode.CallKind.NORMAL, Set.of(node.call().name()));
                yield CpgPathElement.Kind.CALL;
            }
            default -> throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                    "unsupported relevant CPG node kind " + node.kind() + ": " + node.id());
        };
    }

    private static void requireCall(
            CpgNode node,
            CpgNode.CallKind expectedKind,
            Set<String> supportedNames) {
        if (node.call() == null || node.call().kind() != expectedKind
                || !supportedNames.contains(node.call().name())) {
            throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                    "unsupported call semantics for node " + node.id());
        }
    }

    private static CpgPathElement.Kind assignmentKind(CpgNode node) {
        if (!(node.expression() instanceof CpgExpression.Binary binary)
                || binary.operator() != CpgExpression.BinaryOperator.ASSIGN) {
            throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                    "assignment has no structured ASSIGN expression: " + node.id());
        }
        if (binary.left() instanceof CpgExpression.FieldRef) {
            return CpgPathElement.Kind.FIELD_WRITE;
        }
        if (!(binary.left() instanceof CpgExpression.SymbolRef symbolRef)) {
            throw unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                    "unsupported assignment destination: " + node.id());
        }
        CpgNode.Symbol destination = node.definitions().stream()
                .filter(symbol -> symbol.id().equals(symbolRef.symbolId()))
                .findFirst()
                .orElseThrow(() -> unsupported(Reason.UNSUPPORTED_RELEVANT_CONSTRUCT,
                        "assignment destination is not defined by node: " + node.id()));
        return destination.pointerDepth() > 0
                ? CpgPathElement.Kind.POINTER_ASSIGNMENT
                : CpgPathElement.Kind.SCALAR_ASSIGNMENT;
    }

    private static CpgPathElement.Category category(CpgPathElement.Kind kind) {
        if (kind == CpgPathElement.Kind.CONTROL_PREDICATE) {
            return CpgPathElement.Category.PATH_CONDITION;
        }
        if (kind == CpgPathElement.Kind.TARGET) {
            return CpgPathElement.Category.TARGET_OPERATION;
        }
        return CpgPathElement.Category.RUNTIME_EVENT;
    }

    private static List<String> distinct(List<String> values) {
        return List.copyOf(new LinkedHashSet<>(values));
    }

    private static UnsupportedCpgPathException unsupported(Reason reason, String message) {
        return new UnsupportedCpgPathException(reason, message);
    }
}
