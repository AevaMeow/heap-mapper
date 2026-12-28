package heapmapper.model;

import java.util.Objects;

public final class PathViolationException extends RuntimeException {

    private final ViolationKind kind;
    private final LifetimeEndReason lifetimeEndReason;

    public PathViolationException(ViolationKind kind, String message) {
        this(kind, message, null);
    }

    private PathViolationException(
            ViolationKind kind, String message, LifetimeEndReason lifetimeEndReason) {
        super(message);
        this.kind = kind;
        this.lifetimeEndReason = lifetimeEndReason;
    }

    public ViolationKind kind() {
        return kind;
    }

    public LifetimeEndReason lifetimeEndReason() {
        return lifetimeEndReason;
    }

    public static PathViolationException nullDereference(String name) {
        return new PathViolationException(
                ViolationKind.NULL_DEREFERENCE,
                "dereference of NULL pointer " + name);
    }

    public static PathViolationException useAfterFree(String name) {
        return new PathViolationException(
                ViolationKind.USE_AFTER_FREE,
                "dereference after free of pointer " + name);
    }

    public static PathViolationException useAfterLifetimeEnd(String name, LifetimeEndReason reason) {
        Objects.requireNonNull(reason, "lifetime end reason");
        return switch (reason) {
            case DEALLOCATED -> new PathViolationException(
                    ViolationKind.USE_AFTER_FREE,
                    "dereference after free of pointer " + name, reason);
            case SCOPE_EXIT -> new PathViolationException(
                    ViolationKind.USE_AFTER_SCOPE_EXIT,
                    "dereference after the scope of the object ended for pointer " + name,
                    reason);
            case UNKNOWN -> new PathViolationException(
                    ViolationKind.DANGLING_POINTER_USE,
                    "dereference after the lifetime of the object ended for an unknown"
                            + " reason for pointer " + name,
                    reason);
        };
    }

    public static PathViolationException doubleFree(String name) {
        return new PathViolationException(
                ViolationKind.DOUBLE_FREE,
                "double free of pointer " + name);
    }

    public static PathViolationException doubleDeallocation(String name, String operation) {
        return new PathViolationException(
                ViolationKind.DOUBLE_FREE,
                "double " + operation + " of pointer " + name);
    }

    public static PathViolationException uninitializedPointerUse(String name) {
        return new PathViolationException(
                ViolationKind.UNINITIALIZED_POINTER_USE,
                "use of uninitialized pointer " + name);
    }
}
