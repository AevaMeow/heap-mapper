package heapmapper.generator;

import heapmapper.extractor.OperationProvenance;

public final class GeneratedTestDataException extends RuntimeException {

    public enum Reason {
        RUNTIME_ALLOCATION_UNSUPPORTED,
        RUNTIME_ROOT_REASSIGNMENT_UNSUPPORTED,
        LOCAL_OBJECT_UNSUPPORTED,
        BACKEND_ALIAS_REFINEMENT_UNSUPPORTED,
        UNSUPPORTED_OPERATION_PHASE,
        UNSUPPORTED_CONSTRAINT,
        UNSUPPORTED_POINTER_STATE,
        BACKEND_RESULT_MISMATCH,
        MISSING_CONCRETE_WITNESS,
        UNRESOLVED_ENTRY_POINTER,
        UNRESOLVED_INPUT_ADDRESS,
        DANGLING_INPUT_REFERENCE,
        UNREACHABLE_INPUT_OBJECT,
        MISSING_POINTER_RELATION,
        MISSING_REQUIRED_SCALAR_VALUE,
        INCONSISTENT_OBJECT_IDENTITY,
        CONSTRAINT_VALIDATION_FAILED,
        INCOMPLETE_INITIAL_STATE,
        STRUCTURE_MISMATCH
    }

    private final Reason reason;
    private final Integer operationIndex;
    private final OperationProvenance provenance;

    public GeneratedTestDataException(Reason reason, String message) {
        this(reason, message, null, null);
    }

    public GeneratedTestDataException(
            Reason reason,
            String message,
            Integer operationIndex,
            OperationProvenance provenance) {
        super(message);
        this.reason = java.util.Objects.requireNonNull(reason, "generation failure reason");
        this.operationIndex = operationIndex;
        this.provenance = provenance;
    }

    public Reason reason() {
        return reason;
    }

    public String reasonCode() {
        return reason.name();
    }

    public Integer operationIndex() {
        return operationIndex;
    }

    public OperationProvenance provenance() {
        return provenance;
    }
}
