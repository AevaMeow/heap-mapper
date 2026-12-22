package heapmapper.extractor;

import heapmapper.cpg.SourceLocation;

import java.util.Objects;

public final class UnsupportedCpgTranslationException extends RuntimeException {

    public enum Reason {
        UNSUPPORTED_EXPRESSION,
        UNSUPPORTED_OPERATOR,
        UNSUPPORTED_FIELD_ACCESS,
        UNRESOLVED_SYMBOL,
        UNDETERMINED_DECLARATION_STATE,
        UNRESOLVED_ALIAS,
        UNSUPPORTED_POINTER_OPERATION,
        UNSUPPORTED_MEMORY_OPERATION,
        UNSUPPORTED_RUNTIME_SEMANTICS,
        UNREPRESENTABLE_PATH_CONSTRAINT,
        INCONSISTENT_PATH_DATA
    }

    private final Reason reason;
    private final String nodeId;
    private final SourceLocation location;
    private final String sourceConstruct;

    public UnsupportedCpgTranslationException(
            Reason reason,
            String nodeId,
            SourceLocation location,
            String sourceConstruct,
            String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "unsupported translation reason");
        this.nodeId = requireText(nodeId, "translation CPG node id");
        this.location = Objects.requireNonNull(location, "translation source location");
        this.sourceConstruct = Objects.requireNonNull(
                sourceConstruct, "translation source construct");
    }

    public Reason reason() {
        return reason;
    }

    public String reasonCode() {
        return reason.name();
    }

    public String nodeId() {
        return nodeId;
    }

    public SourceLocation location() {
        return location;
    }

    public String sourceConstruct() {
        return sourceConstruct;
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value;
    }
}
