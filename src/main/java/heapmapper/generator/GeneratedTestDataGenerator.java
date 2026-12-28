package heapmapper.generator;

import heapmapper.extractor.ExtractedPath;
import heapmapper.extractor.OperationPhase;
import heapmapper.extractor.OperationProvenance;
import heapmapper.mapper.AddressMapper;
import heapmapper.model.AllocationFamily;
import heapmapper.model.InfeasiblePathException;
import heapmapper.model.MappingResult;

import java.util.List;
import java.util.Objects;

import static heapmapper.generator.TestDataGenerationResult.FailureReason;

/** Runs the existing backend and materializes its supported concrete input witness. */
public final class GeneratedTestDataGenerator {

    private final GeneratedTestDataBuilder builder = new GeneratedTestDataBuilder();
    private final GeneratedTestDataValidator validator = new GeneratedTestDataValidator();

    public TestDataGenerationResult generate(ExtractedPath path) {
        return generate(path, AllocationFamily.MALLOC);
    }

    public TestDataGenerationResult generate(ExtractedPath path, AllocationFamily inputFamily) {
        Objects.requireNonNull(path, "extracted path");
        Objects.requireNonNull(inputFamily, "input allocation family");
        try {
            builder.validateSupportedPath(path);
        } catch (GeneratedTestDataException failure) {
            return toFailure(failure);
        }
        MappingResult mapping;
        try {
            mapping = new AddressMapper(
                    path.document().entryPointer(),
                    path.document().targetFunction(),
                    path.document().structure(),
                    inputFamily)
                    .processPath(path.document().operations(), phases(path));
        } catch (InfeasiblePathException infeasible) {
            Integer index = infeasible.operationIndex();
            return new TestDataGenerationResult.Failure(
                    FailureReason.INFEASIBLE_PATH,
                    infeasible.getMessage(),
                    index,
                    index == null ? null : path.provenance().get(index));
        } catch (IllegalArgumentException unsupported) {
            return new TestDataGenerationResult.Failure(
                    FailureReason.BACKEND_UNSUPPORTED,
                    unsupported.getMessage(),
                    null,
                    null);
        }

        try {
            GeneratedTestData data = builder.build(path, mapping);
            validator.validate(data, path, mapping);
            return new TestDataGenerationResult.Success(data, mapping);
        } catch (GeneratedTestDataException failure) {
            return toFailure(failure);
        }
    }

    private static List<OperationPhase> phases(ExtractedPath path) {
        return path.provenance().stream().map(OperationProvenance::phase).toList();
    }

    private static TestDataGenerationResult.Failure toFailure(
            GeneratedTestDataException failure) {
        return new TestDataGenerationResult.Failure(
                FailureReason.valueOf(failure.reasonCode()),
                failure.getMessage(),
                failure.operationIndex(),
                failure.provenance());
    }
}
