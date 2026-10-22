package heapmapper.extractor;

import heapmapper.cpg.CpgExpression;
import heapmapper.cpg.CpgNode;

import java.util.List;
import java.util.Objects;

/** One untranslated semantic event on the selected CPG path. */
public record CpgPathElement(
        String nodeId,
        Kind kind,
        Category category,
        CpgExpression expression,
        CpgNode.Call call,
        List<CpgNode.Symbol> definitions,
        List<CpgNode.Symbol> uses,
        List<CpgNode.FieldAccess> fieldAccesses,
        BranchPolarity branchPolarity,
        List<String> dataDependencyIds,
        List<String> controllingPredicateIds,
        CpgPathProvenance provenance) {

    public enum Kind {
        CONTROL_PREDICATE,
        POINTER_ASSIGNMENT,
        SCALAR_ASSIGNMENT,
        FIELD_READ,
        FIELD_WRITE,
        ALLOCATION,
        DEALLOCATION,
        CALL,
        TARGET
    }

    public enum Category {
        PATH_CONDITION,
        RUNTIME_EVENT,
        TARGET_OPERATION
    }

    public enum BranchPolarity {
        TRUE,
        FALSE,
        UNCONDITIONAL
    }

    public CpgPathElement {
        requireText(nodeId, "path element node id");
        Objects.requireNonNull(kind, "path element kind");
        Objects.requireNonNull(category, "path element category");
        Objects.requireNonNull(branchPolarity, "path element branch polarity");
        definitions = List.copyOf(Objects.requireNonNull(definitions, "path element definitions"));
        uses = List.copyOf(Objects.requireNonNull(uses, "path element uses"));
        fieldAccesses = List.copyOf(
                Objects.requireNonNull(fieldAccesses, "path element field accesses"));
        dataDependencyIds = copyIds(dataDependencyIds, "data dependency id");
        controllingPredicateIds = copyIds(
                controllingPredicateIds, "controlling predicate id");
        Objects.requireNonNull(provenance, "path element provenance");

        if (kind == Kind.CONTROL_PREDICATE) {
            if (category != Category.PATH_CONDITION || expression == null
                    || branchPolarity == BranchPolarity.UNCONDITIONAL) {
                throw new IllegalArgumentException(
                        "control predicate requires an expression and a conditional branch");
            }
        } else if (branchPolarity != BranchPolarity.UNCONDITIONAL) {
            throw new IllegalArgumentException(
                    "only control predicates may carry conditional branch polarity");
        }
        if (kind == Kind.TARGET && category != Category.TARGET_OPERATION) {
            throw new IllegalArgumentException("target element requires TARGET_OPERATION category");
        }
        if (kind != Kind.TARGET && category == Category.TARGET_OPERATION) {
            throw new IllegalArgumentException("only target element may be TARGET_OPERATION");
        }
        if ((kind == Kind.ALLOCATION || kind == Kind.DEALLOCATION || kind == Kind.CALL)
                && call == null) {
            throw new IllegalArgumentException(kind + " path element requires call semantics");
        }
    }

    private static List<String> copyIds(List<String> values, String label) {
        var copy = List.copyOf(Objects.requireNonNull(values, label + "s"));
        copy.forEach(value -> requireText(value, label));
        return copy;
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
    }
}
