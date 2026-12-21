package heapmapper.generator;

import heapmapper.extractor.OperationProvenance;
import heapmapper.model.MappingResult;

import java.util.Objects;

public sealed interface TestDataGenerationResult
        permits TestDataGenerationResult.Success, TestDataGenerationResult.Failure {

    enum Status {
        SUCCESS,
        UNSAT,
        UNSUPPORTED_SEMANTICS,
        MISSING_WITNESS,
        INVALID_WITNESS,
        INCOMPLETE_INITIAL_STATE
    }

    enum FailureReason {
        INFEASIBLE_PATH(Status.UNSAT),
        BACKEND_UNSUPPORTED(Status.UNSUPPORTED_SEMANTICS),
        RUNTIME_FIELD_STORE_UNSUPPORTED(Status.UNSUPPORTED_SEMANTICS),
        RUNTIME_ALLOCATION_UNSUPPORTED(Status.UNSUPPORTED_SEMANTICS),
        RUNTIME_ROOT_REASSIGNMENT_UNSUPPORTED(Status.UNSUPPORTED_SEMANTICS),
        BACKEND_ALIAS_REFINEMENT_UNSUPPORTED(Status.UNSUPPORTED_SEMANTICS),
        UNSUPPORTED_POINTER_STATE(Status.UNSUPPORTED_SEMANTICS),
        UNSUPPORTED_OPERATION_PHASE(Status.UNSUPPORTED_SEMANTICS),
        UNSUPPORTED_CONSTRAINT(Status.UNSUPPORTED_SEMANTICS),
        MISSING_CONCRETE_WITNESS(Status.MISSING_WITNESS),
        UNRESOLVED_ENTRY_POINTER(Status.MISSING_WITNESS),
        UNRESOLVED_INPUT_ADDRESS(Status.INCOMPLETE_INITIAL_STATE),
        MISSING_POINTER_RELATION(Status.INCOMPLETE_INITIAL_STATE),
        MISSING_REQUIRED_SCALAR_VALUE(Status.INCOMPLETE_INITIAL_STATE),
        INCOMPLETE_INITIAL_STATE(Status.INCOMPLETE_INITIAL_STATE),
        BACKEND_RESULT_MISMATCH(Status.INVALID_WITNESS),
        DANGLING_INPUT_REFERENCE(Status.INVALID_WITNESS),
        UNREACHABLE_INPUT_OBJECT(Status.INVALID_WITNESS),
        INCONSISTENT_OBJECT_IDENTITY(Status.INVALID_WITNESS),
        CONSTRAINT_VALIDATION_FAILED(Status.INVALID_WITNESS),
        STRUCTURE_MISMATCH(Status.INVALID_WITNESS);

        private final Status status;

        FailureReason(Status status) {
            this.status = status;
        }

        public Status status() {
            return status;
        }
    }

    Status status();

    record Success(GeneratedTestData testData, MappingResult mapping)
            implements TestDataGenerationResult {
        public Success {
            Objects.requireNonNull(testData, "generated test data");
            Objects.requireNonNull(mapping, "backend mapping result");
        }

        @Override
        public Status status() {
            return Status.SUCCESS;
        }
    }

    record Failure(
            FailureReason reason,
            String diagnostic,
            Integer operationIndex,
            OperationProvenance provenance) implements TestDataGenerationResult {
        public Failure {
            Objects.requireNonNull(reason, "generation failure reason");
            requireText(diagnostic, "generation failure diagnostic");
        }

        @Override
        public Status status() {
            return reason.status();
        }

        public String reasonCode() {
            return reason.name();
        }
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
    }
}
