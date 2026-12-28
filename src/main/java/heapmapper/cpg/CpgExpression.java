package heapmapper.cpg;

import java.util.Objects;

/** Structured expression semantics independent of diagnostic source text. */
public sealed interface CpgExpression
        permits CpgExpression.SymbolRef,
                CpgExpression.NullLiteral,
                CpgExpression.IntegerLiteral,
                CpgExpression.FieldRef,
                CpgExpression.Binary,
                CpgExpression.AddressOf {

    enum BinaryOperator {
        EQUALS,
        NOT_EQUALS,
        ASSIGN
    }

    record SymbolRef(String symbolId) implements CpgExpression {

        public SymbolRef {
            requireText(symbolId, "expression symbol id");
        }
    }

    record NullLiteral() implements CpgExpression {}

    record IntegerLiteral(int value) implements CpgExpression {}

    record FieldRef(
            String baseSymbolId,
            String fieldName,
            String ownerTypeId,
            String resultTypeId) implements CpgExpression {

        public FieldRef {
            requireText(baseSymbolId, "field expression base symbol id");
            requireText(fieldName, "field expression field name");
            requireText(ownerTypeId, "field expression owner type id");
            requireText(resultTypeId, "field expression result type id");
        }
    }

    record AddressOf(String symbolId) implements CpgExpression {

        public AddressOf {
            requireText(symbolId, "address-of symbol id");
        }
    }

    record Binary(
            BinaryOperator operator,
            CpgExpression left,
            CpgExpression right) implements CpgExpression {

        public Binary {
            Objects.requireNonNull(operator, "binary expression operator");
            Objects.requireNonNull(left, "binary expression left operand");
            Objects.requireNonNull(right, "binary expression right operand");
        }
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
