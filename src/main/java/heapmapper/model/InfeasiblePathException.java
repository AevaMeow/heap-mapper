package heapmapper.model;

public class InfeasiblePathException extends RuntimeException {

    private final Integer operationIndex;

    public InfeasiblePathException(String message) {
        this(message, null);
    }

    private InfeasiblePathException(String message, Integer operationIndex) {
        super(message);
        this.operationIndex = operationIndex;
    }

    public Integer operationIndex() {
        return operationIndex;
    }

    public InfeasiblePathException atOperation(int index) {
        return operationIndex == null
                ? new InfeasiblePathException(getMessage(), index)
                : this;
    }

    public static InfeasiblePathException pointerEqualityConflict() {
        return new InfeasiblePathException("conflicting pointer equality constraints");
    }

    public static InfeasiblePathException pointerInequalityConflict() {
        return new InfeasiblePathException("conflicting pointer inequality constraints");
    }

    public static InfeasiblePathException nullabilityConflict(String name) {
        return new InfeasiblePathException(name + " is both NULL and non-NULL");
    }

}
