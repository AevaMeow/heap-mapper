package heapmapper.extractor;

import java.util.Objects;

public final class UnsupportedCpgPathException extends RuntimeException {

    public enum Reason {
        TARGET_NOT_FOUND,
        AMBIGUOUS_TARGET,
        AMBIGUOUS_CFG_PATH,
        LOOPS_UNSUPPORTED,
        INTERPROCEDURAL_FLOW,
        UNKNOWN_BRANCH_POLARITY,
        UNSUPPORTED_RELEVANT_CONSTRUCT
    }

    private final Reason reason;

    public UnsupportedCpgPathException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "unsupported CPG path reason");
    }

    public Reason reason() {
        return reason;
    }

    public String reasonCode() {
        return reason.name();
    }
}
