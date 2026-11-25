package heapmapper.extractor;

import heapmapper.cpg.OperationFlowGraph;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Classifies bounded intraprocedural operation pairs without selecting a concrete path. */
public final class DynamicObjectSequenceAnalyzer {

    public List<DynamicObjectSequenceResult> analyze(OperationFlowGraph graph) {
        Map<String, OperationFlowGraph.Definition> definitions = new HashMap<>();
        graph.definitions().forEach(definition -> definitions.put(definition.id(), definition));
        Map<String, List<String>> outgoing = outgoing(graph);
        var results = new ArrayList<DynamicObjectSequenceResult>();

        for (OperationFlowGraph.Operation first : graph.operations()) {
            if (!first.entryReachable()) continue;
            for (OperationFlowGraph.Operation target : graph.operations()) {
                if (!target.entryReachable()) continue;
                if (first.id().equals(target.id())) {
                    if (first.kind() == OperationFlowGraph.Operation.Kind.FREE
                            && reachesAfterStep(first.id(), first.id(), outgoing)) {
                        results.add(loopResult(graph, definitions, first));
                    }
                    continue;
                }
                PairKind pair = pairKind(first.kind(), target.kind());
                if (pair == null || !reaches(first.id(), target.id(), outgoing, null)) continue;
                DynamicObjectSequenceResult result =
                        classify(graph, definitions, outgoing, first, target, pair);
                if (result != null) results.add(result);
            }
        }

        Set<String> unsafeReadIds = new HashSet<>();
        for (DynamicObjectSequenceResult result : results) {
            if (result.sequence()
                            == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE
                    && result.status() != DynamicObjectSequenceResult.Status.UNSUPPORTED) {
                unsafeReadIds.add(result.target().id());
            }
        }
        results.removeIf(result -> result.sequence()
                        == DynamicObjectSequenceResult.Sequence.FIELD_READ_BEFORE_FREE
                && unsafeReadIds.contains(result.first().id()));

        results.sort(Comparator
                .comparing((DynamicObjectSequenceResult result) ->
                        result.target().location().file())
                .thenComparingInt(result -> result.target().location().line())
                .thenComparingInt(result -> result.target().location().column() == null
                        ? Integer.MAX_VALUE
                        : result.target().location().column())
                .thenComparing(DynamicObjectSequenceResult::sequence)
                .thenComparing(result -> result.first().id()));
        return List.copyOf(results);
    }

    private DynamicObjectSequenceResult classify(
            OperationFlowGraph graph,
            Map<String, OperationFlowGraph.Definition> definitions,
            Map<String, List<String>> outgoing,
            OperationFlowGraph.Operation first,
            OperationFlowGraph.Operation target,
            PairKind pair) {
        var firstIdentity = identity(first, definitions);
        var targetIdentity = identity(target, definitions);
        var shared = new ArrayList<>(firstIdentity.roots());
        shared.retainAll(targetIdentity.roots());
        shared.sort(String::compareTo);

        DynamicObjectSequenceResult.Status status;
        String reason;
        if (first.support() == OperationFlowGraph.Operation.Support.UNSUPPORTED
                || target.support() == OperationFlowGraph.Operation.Support.UNSUPPORTED) {
            status = DynamicObjectSequenceResult.Status.UNSUPPORTED;
            reason = first.support() == OperationFlowGraph.Operation.Support.UNSUPPORTED
                    ? first.reason()
                    : target.reason();
        } else if (firstIdentity.unknown() || targetIdentity.unknown()
                || firstIdentity.roots().isEmpty() || targetIdentity.roots().isEmpty()) {
            status = DynamicObjectSequenceResult.Status.UNDETERMINED;
            reason = "pointer value identity is not proven by reaching definitions";
        } else if (shared.isEmpty()) {
            status = pair.outcome() == DynamicObjectSequenceResult.Outcome.VIOLATION
                    ? DynamicObjectSequenceResult.Status.POTENTIAL
                    : DynamicObjectSequenceResult.Status.UNDETERMINED;
            reason = "distinct pointer definitions may still alias without disequality evidence";
        } else if (firstIdentity.roots().size() != 1 || targetIdentity.roots().size() != 1) {
            status = DynamicObjectSequenceResult.Status.POTENTIAL;
            reason = "multiple reaching definitions may identify the same pointer value";
        } else if (dominates(graph.method().entryId(), first.id(), target.id(), outgoing)) {
            status = DynamicObjectSequenceResult.Status.CONFIRMED;
            reason = "the first operation dominates the target with the same pointer value";
        } else {
            status = DynamicObjectSequenceResult.Status.POTENTIAL;
            reason = "a CFG path orders the operations, but the first is optional";
        }

        return new DynamicObjectSequenceResult(
                pair.sequence(),
                pair.outcome(),
                status,
                first,
                target,
                shared,
                reason,
                target.target(graph.method().name()));
    }

    private static DynamicObjectSequenceResult loopResult(
            OperationFlowGraph graph,
            Map<String, OperationFlowGraph.Definition> definitions,
            OperationFlowGraph.Operation operation) {
        Identity identity = identity(operation, definitions);
        var roots = new ArrayList<>(identity.roots());
        roots.sort(String::compareTo);
        return new DynamicObjectSequenceResult(
                DynamicObjectSequenceResult.Sequence.DOUBLE_FREE,
                DynamicObjectSequenceResult.Outcome.VIOLATION,
                DynamicObjectSequenceResult.Status.UNSUPPORTED,
                operation,
                operation,
                roots,
                "LOOPS_UNSUPPORTED: one static free may execute repeatedly",
                operation.target(graph.method().name()));
    }

    private static Identity identity(
            OperationFlowGraph.Operation operation,
            Map<String, OperationFlowGraph.Definition> definitions) {
        var roots = new LinkedHashSet<String>();
        boolean unknown = operation.reachingDefinitionIds().isEmpty();
        for (String definitionId : operation.reachingDefinitionIds()) {
            unknown |= collectRoots(definitionId, definitions, new HashSet<>(), roots);
        }
        return new Identity(Set.copyOf(roots), unknown);
    }

    private static boolean collectRoots(
            String definitionId,
            Map<String, OperationFlowGraph.Definition> definitions,
            Set<String> visiting,
            Set<String> roots) {
        OperationFlowGraph.Definition definition = definitions.get(definitionId);
        if (definition == null || !visiting.add(definitionId)) return true;
        try {
            return switch (definition.origin()) {
                case PARAMETER_INPUT, FIELD_READ -> {
                    roots.add(definition.id());
                    yield false;
                }
                case NULL -> false;
                case UNKNOWN -> true;
                case ALIAS -> {
                    boolean unknown = false;
                    for (String source : definition.sourceDefinitionIds()) {
                        unknown |= collectRoots(source, definitions, visiting, roots);
                    }
                    yield unknown;
                }
            };
        } finally {
            visiting.remove(definitionId);
        }
    }

    private static boolean dominates(
            String entry,
            String candidate,
            String target,
            Map<String, List<String>> outgoing) {
        return reaches(candidate, target, outgoing, null)
                && !reaches(entry, target, outgoing, candidate);
    }

    private static boolean reaches(
            String start,
            String target,
            Map<String, List<String>> outgoing,
            String excluded) {
        if (start.equals(excluded)) return false;
        var pending = new ArrayDeque<String>();
        var visited = new HashSet<String>();
        pending.add(start);
        while (!pending.isEmpty()) {
            String current = pending.removeFirst();
            if (current.equals(target)) return true;
            if (!visited.add(current)) continue;
            for (String next : outgoing.getOrDefault(current, List.of())) {
                if (!next.equals(excluded)) pending.addLast(next);
            }
        }
        return false;
    }

    private static boolean reachesAfterStep(
            String start, String target, Map<String, List<String>> outgoing) {
        for (String successor : outgoing.getOrDefault(start, List.of())) {
            if (reaches(successor, target, outgoing, null)) return true;
        }
        return false;
    }

    private static Map<String, List<String>> outgoing(OperationFlowGraph graph) {
        var result = new HashMap<String, List<String>>();
        for (OperationFlowGraph.CfgEdge edge : graph.cfgEdges()) {
            result.computeIfAbsent(edge.sourceId(), ignored -> new ArrayList<>())
                    .add(edge.targetId());
        }
        return result;
    }

    private static PairKind pairKind(
            OperationFlowGraph.Operation.Kind first,
            OperationFlowGraph.Operation.Kind target) {
        if (first == OperationFlowGraph.Operation.Kind.FREE
                && target == OperationFlowGraph.Operation.Kind.FIELD_READ) {
            return new PairKind(
                    DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE,
                    DynamicObjectSequenceResult.Outcome.VIOLATION);
        }
        if (first == OperationFlowGraph.Operation.Kind.FREE
                && target == OperationFlowGraph.Operation.Kind.FREE) {
            return new PairKind(
                    DynamicObjectSequenceResult.Sequence.DOUBLE_FREE,
                    DynamicObjectSequenceResult.Outcome.VIOLATION);
        }
        if (first == OperationFlowGraph.Operation.Kind.FIELD_READ
                && target == OperationFlowGraph.Operation.Kind.FREE) {
            return new PairKind(
                    DynamicObjectSequenceResult.Sequence.FIELD_READ_BEFORE_FREE,
                    DynamicObjectSequenceResult.Outcome.SAFE_CONTROL);
        }
        return null;
    }

    private record Identity(Set<String> roots, boolean unknown) {}

    private record PairKind(
            DynamicObjectSequenceResult.Sequence sequence,
            DynamicObjectSequenceResult.Outcome outcome) {}
}
