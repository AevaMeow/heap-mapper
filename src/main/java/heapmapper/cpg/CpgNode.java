package heapmapper.cpg;

import java.util.List;
import java.util.Objects;

/**
 * A frontend-neutral CPG node. {@code code} is diagnostic text only; consumers
 * must use the structured symbols, field accesses, calls, types, and edges for
 * semantic decisions. Node IDs identify one imported graph and are not stable
 * across imports.
 */
public record CpgNode(
        String id,
        Kind kind,
        String code,
        String typeId,
        SourceLocation location,
        List<Symbol> definitions,
        List<Symbol> uses,
        List<FieldAccess> fieldAccesses,
        CpgExpression expression,
        Call call) {

    public enum Kind {
        PARAMETER,
        LOCAL,
        CONTROL,
        ASSIGNMENT,
        FIELD_READ,
        FIELD_WRITE,
        CALL,
        ALLOCATION,
        DEALLOCATION,
        RETURN,
        TARGET,
        OTHER
    }

    public enum AccessKind {
        READ,
        WRITE
    }

    public enum CallKind {
        NORMAL,
        MALLOC,
        FREE,
        OTHER
    }

    public CpgNode {
        requireText(id, "CPG node id");
        Objects.requireNonNull(kind, "CPG node kind");
        Objects.requireNonNull(code, "CPG node code");
        if (typeId != null && typeId.isBlank()) {
            throw new IllegalArgumentException("CPG node type id must not be blank");
        }
        Objects.requireNonNull(location, "CPG node location");
        definitions = copy(definitions, "CPG node definitions");
        uses = copy(uses, "CPG node uses");
        fieldAccesses = copy(fieldAccesses, "CPG node field accesses");
        if (requiresExpression(kind) && expression == null) {
            throw new IllegalArgumentException(kind + " node requires a structured expression");
        }
        if (kind == Kind.TARGET && expression == null && call == null) {
            throw new IllegalArgumentException(
                    "TARGET node requires a structured expression or call");
        }
        if ((kind == Kind.CALL || kind == Kind.ALLOCATION || kind == Kind.DEALLOCATION)
                && call == null) {
            throw new IllegalArgumentException(kind + " node requires structured call semantics");
        }
    }

    public record Symbol(
            String id,
            String declarationId,
            String name,
            String typeId,
            int pointerDepth,
            SourceLocation location) {

        public Symbol {
            requireText(id, "symbol id");
            requireText(declarationId, "symbol declaration id");
            requireText(name, "symbol name");
            requireText(typeId, "symbol type id");
            if (pointerDepth < 0) {
                throw new IllegalArgumentException("symbol pointer depth must not be negative");
            }
        }

        public Symbol(
                String id,
                String declarationId,
                String name,
                String typeId,
                int pointerDepth) {
            this(id, declarationId, name, typeId, pointerDepth, null);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Symbol symbol
                    && pointerDepth == symbol.pointerDepth
                    && id.equals(symbol.id)
                    && declarationId.equals(symbol.declarationId)
                    && name.equals(symbol.name)
                    && typeId.equals(symbol.typeId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, declarationId, name, typeId, pointerDepth);
        }
    }

    public record FieldAccess(
            String baseSymbolId,
            String fieldName,
            String ownerTypeId,
            String resultTypeId,
            AccessKind access) {

        public FieldAccess {
            requireText(baseSymbolId, "field access base symbol id");
            requireText(fieldName, "field access field name");
            requireText(ownerTypeId, "field access owner type id");
            requireText(resultTypeId, "field access result type id");
            Objects.requireNonNull(access, "field access kind");
        }
    }

    public record Call(
            String name,
            String fullName,
            CallKind kind,
            List<String> argumentSymbolIds) {

        public Call {
            requireText(name, "call name");
            if (fullName != null && fullName.isBlank()) {
                throw new IllegalArgumentException("call full name must not be blank");
            }
            Objects.requireNonNull(kind, "call kind");
            argumentSymbolIds = copy(argumentSymbolIds, "call argument symbol ids");
            for (String argument : argumentSymbolIds) {
                requireText(argument, "call argument symbol id");
            }
        }
    }

    private static <T> List<T> copy(List<T> values, String label) {
        Objects.requireNonNull(values, label);
        return List.copyOf(values);
    }

    private static boolean requiresExpression(Kind kind) {
        return kind == Kind.CONTROL
                || kind == Kind.ASSIGNMENT
                || kind == Kind.FIELD_READ
                || kind == Kind.FIELD_WRITE;
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
