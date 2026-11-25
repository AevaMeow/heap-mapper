package heapmapper.cpg;

import java.util.Objects;

/** A source operation that can be selected as the sole target of a CPG slice. */
public sealed interface OperationCandidate
        permits OperationCandidate.FieldRead, OperationCandidate.Free {

    enum Kind {
        FIELD_READ,
        FREE
    }

    Kind kind();

    TargetPoint target();

    String code();

    record FieldRead(
            TargetPoint target,
            String code,
            String baseSymbol,
            String fieldName) implements OperationCandidate {

        public FieldRead {
            requireTarget(target);
            code = requireText(code, "field-read code");
            baseSymbol = requireText(baseSymbol, "field-read base symbol");
            fieldName = requireText(fieldName, "field-read field name");
        }

        @Override
        public Kind kind() {
            return Kind.FIELD_READ;
        }
    }

    record Free(
            TargetPoint target,
            String code,
            String argumentSymbol) implements OperationCandidate {

        public Free {
            requireTarget(target);
            code = requireText(code, "free code");
            argumentSymbol = requireText(argumentSymbol, "free argument symbol");
        }

        @Override
        public Kind kind() {
            return Kind.FREE;
        }
    }

    private static void requireTarget(TargetPoint target) {
        Objects.requireNonNull(target, "operation candidate target");
        if (target.location().column() == null) {
            throw new IllegalArgumentException(
                    "operation candidate requires an exact source column");
        }
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return value.strip();
    }
}
