package heapmapper.model;

import java.util.Objects;
import java.util.regex.Pattern;

public sealed interface PathOperation
        permits PathOperation.Constraint, PathOperation.Assign,
                PathOperation.Malloc, PathOperation.Free, PathOperation.Deref,
                PathOperation.Declare, PathOperation.AddrOf,
                PathOperation.EnterScope, PathOperation.LeaveScope,
                PathOperation.Calloc, PathOperation.New, PathOperation.NewArray,
                PathOperation.Delete, PathOperation.DeleteArray {

    Pattern C_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    record Constraint(String expr) implements PathOperation {}

    record Assign(String lhs, String rhs) implements PathOperation {}

    record Malloc(String var) implements PathOperation {}

    record Free(String var) implements PathOperation {}

    record Calloc(String var) implements PathOperation {}

    record New(String var) implements PathOperation {}

    record NewArray(String var) implements PathOperation {}

    record Delete(String var) implements PathOperation {}

    record DeleteArray(String var) implements PathOperation {}

    record Deref(String expr) implements PathOperation {}

    record AddrOf(String var, MemoryOrigin origin) implements PathOperation {

        public AddrOf {
            Objects.requireNonNull(var, "declared object");
            Objects.requireNonNull(origin, "object origin");
            if (!C_IDENTIFIER.matcher(var).matches() || "NULL".equals(var)) {
                throw new IllegalArgumentException("invalid declared object variable: " + var);
            }
            if (origin == MemoryOrigin.HEAP) {
                throw new IllegalArgumentException(
                        "a heap object is created by malloc, not by a declaration: " + var);
            }
        }
    }

    record EnterScope() implements PathOperation {}

    record LeaveScope() implements PathOperation {}

    record Declare(String var, PointerValue initial) implements PathOperation {

        public Declare {
            Objects.requireNonNull(var, "declared variable");
            Objects.requireNonNull(initial, "initial pointer state");
            if (!C_IDENTIFIER.matcher(var).matches() || "NULL".equals(var)) {
                throw new IllegalArgumentException("invalid declared pointer variable: " + var);
            }
            if (!(initial instanceof PointerValue.UninitializedPtr)
                    && !(initial instanceof PointerValue.NullPtr)
                    && !(initial instanceof PointerValue.UnknownPtr)) {
                throw new IllegalArgumentException(
                        "pointer declaration must start uninitialized, NULL or unknown: " + var);
            }
        }
    }
}
