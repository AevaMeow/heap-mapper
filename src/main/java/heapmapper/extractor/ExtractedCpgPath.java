package heapmapper.extractor;

import heapmapper.cpg.TargetPoint;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** A frontend-neutral, ordered CPG path that has not been translated to PathOperation. */
public record ExtractedCpgPath(
        TargetPoint target,
        CpgPathElement targetNode,
        List<CpgPathElement> elements,
        List<DataDependency> dataDependencies,
        List<ControlDependency> controlDependencies) {

    public ExtractedCpgPath {
        Objects.requireNonNull(target, "extracted path target");
        Objects.requireNonNull(targetNode, "extracted path target node");
        elements = List.copyOf(Objects.requireNonNull(elements, "extracted path elements"));
        dataDependencies = List.copyOf(
                Objects.requireNonNull(dataDependencies, "extracted data dependencies"));
        controlDependencies = List.copyOf(
                Objects.requireNonNull(controlDependencies, "extracted control dependencies"));
        if (elements.isEmpty() || elements.getLast() != targetNode) {
            throw new IllegalArgumentException("target node must be the final path element");
        }
        if (targetNode.kind() != CpgPathElement.Kind.TARGET) {
            throw new IllegalArgumentException("extracted target node must have kind TARGET");
        }
        var ids = new HashSet<String>();
        for (CpgPathElement element : elements) {
            if (!ids.add(element.nodeId())) {
                throw new IllegalArgumentException(
                        "duplicate extracted path element: " + element.nodeId());
            }
        }
    }

    public record DataDependency(String producerId, String consumerId, String symbolId) {
        public DataDependency {
            requireText(producerId, "data producer id");
            requireText(consumerId, "data consumer id");
            requireText(symbolId, "data dependency symbol id");
        }
    }

    public record ControlDependency(
            String predicateId,
            String controlledId,
            CpgPathElement.BranchPolarity requiredBranch) {
        public ControlDependency {
            requireText(predicateId, "control predicate id");
            requireText(controlledId, "controlled node id");
            Objects.requireNonNull(requiredBranch, "required control branch");
            if (requiredBranch == CpgPathElement.BranchPolarity.UNCONDITIONAL) {
                throw new IllegalArgumentException("control dependency requires TRUE or FALSE");
            }
        }
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
    }
}
