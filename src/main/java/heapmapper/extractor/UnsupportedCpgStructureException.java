package heapmapper.extractor;

import java.util.Objects;

public final class UnsupportedCpgStructureException extends RuntimeException {

    public enum Reason {
        NO_ROOT_POINTER,
        MULTIPLE_ROOT_POINTERS,
        POINTER_DEPTH_GT_ONE,
        UNSUPPORTED_FIELD_TYPE,
        ARRAY_FIELD,
        UNION_TYPE,
        FUNCTION_POINTER_FIELD,
        FOREIGN_STRUCT_POINTER,
        HETEROGENEOUS_RECURSION,
        UNRESOLVED_TYPE,
        NO_RECURSIVE_POINTER_FIELD,
        AMBIGUOUS_TYPE_DECL,
        AMBIGUOUS_TARGET_METHOD
    }

    private final Reason reason;

    public UnsupportedCpgStructureException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "unsupported structure reason");
    }

    public Reason reason() {
        return reason;
    }

    public String reasonCode() {
        return reason.name();
    }
}
