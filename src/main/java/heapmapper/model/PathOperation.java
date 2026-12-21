package heapmapper.model;

import java.util.Objects;
import java.util.regex.Pattern;

public sealed interface PathOperation
        permits PathOperation.Constraint, PathOperation.Assign,
                PathOperation.Malloc, PathOperation.Free, PathOperation.Deref,
                PathOperation.Declare {

    Pattern C_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    record Constraint(String expr) implements PathOperation {}

    record Assign(String lhs, String rhs) implements PathOperation {}

    record Malloc(String var) implements PathOperation {}

    record Free(String var) implements PathOperation {}

    record Deref(String expr) implements PathOperation {}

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
