package heapmapper.pipeline;

import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.TargetPoint;
import heapmapper.extractor.EntryPointerResolution;
import heapmapper.extractor.ExtractedCpgPath;
import heapmapper.extractor.ExtractedPath;
import heapmapper.generator.GeneratedTestData;
import heapmapper.model.MappingResult;
import heapmapper.model.StructureModel;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Independent source-to-test-data outcomes for a target batch. */
public record SourceTargetBatchResult(List<TargetResult> entries) {

    public enum Status {
        GENERATED,
        UNSAT,
        UNSUPPORTED,
        TECHNICAL_FAILURE
    }

    public enum Stage {
        NONE,
        SLICE_EXPORT,
        STRUCTURE_EXTRACTION,
        PATH_EXTRACTION,
        ENTRY_POINTER_RESOLUTION,
        TRANSLATION,
        GENERATION
    }

    public SourceTargetBatchResult {
        entries = List.copyOf(Objects.requireNonNull(entries, "source target batch entries"));
    }

    public record TargetResult(
            TargetPoint target,
            Status status,
            Stage lastSuccessfulStage,
            Stage failedStage,
            String reasonCode,
            String diagnostic,
            Artifacts artifacts,
            Duration processingTime,
            GeneratedStructureSize generatedStructureSize) {

        public TargetResult {
            Objects.requireNonNull(target, "source target result target");
            Objects.requireNonNull(status, "source target result status");
            Objects.requireNonNull(lastSuccessfulStage, "last successful pipeline stage");
            Objects.requireNonNull(artifacts, "source target artifacts");
            Objects.requireNonNull(processingTime, "source target processing time");
            if (processingTime.isNegative()) {
                throw new IllegalArgumentException("source target processing time must not be negative");
            }
            if (lastSuccessfulStage != artifacts.completedStage()) {
                throw new IllegalArgumentException(
                        "last successful stage does not match the artifact prefix");
            }
            if (artifacts.slice() != null && !targetMatches(target, artifacts.slice().target().point())) {
                throw new IllegalArgumentException("result target does not match its CPG slice");
            }

            if (status == Status.GENERATED) {
                if (lastSuccessfulStage != Stage.GENERATION || failedStage != null
                        || reasonCode != null || diagnostic != null
                        || generatedStructureSize == null || !artifacts.complete()) {
                    throw new IllegalArgumentException(
                            "generated result requires complete artifacts and no failure");
                }
            } else {
                Objects.requireNonNull(failedStage, "failed pipeline stage");
                reasonCode = requireText(reasonCode, "pipeline failure reason code");
                diagnostic = requireText(diagnostic, "pipeline failure diagnostic");
                if (failedStage == Stage.NONE
                        || failedStage.ordinal() != lastSuccessfulStage.ordinal() + 1) {
                    throw new IllegalArgumentException(
                            "failed stage must immediately follow the last successful stage");
                }
                if (generatedStructureSize != null || artifacts.generatedTestData() != null) {
                    throw new IllegalArgumentException(
                            "failed result must not contain generated structure data");
                }
            }
        }
    }

    public record Artifacts(
            CpgSlice slice,
            StructureModel structure,
            ExtractedCpgPath extractedPath,
            EntryPointerResolution entryPointer,
            ExtractedPath translatedPath,
            GeneratedTestData generatedTestData,
            MappingResult mappingResult) {

        public Artifacts {
            requirePrefix(structure, slice, "structure requires a CPG slice");
            requirePrefix(extractedPath, structure, "extracted path requires a structure");
            requirePrefix(entryPointer, extractedPath, "entry pointer requires an extracted path");
            requirePrefix(translatedPath, entryPointer, "translated path requires an entry pointer");
            if ((generatedTestData == null) != (mappingResult == null)) {
                throw new IllegalArgumentException(
                        "generated data and mapping result must be present together");
            }
            requirePrefix(generatedTestData, translatedPath,
                    "generated data requires a translated path");
            if (extractedPath != null
                    && !targetMatches(slice.target().point(), extractedPath.target())) {
                throw new IllegalArgumentException(
                        "extracted path target does not match the CPG slice");
            }
            if (entryPointer != null
                    && !slice.method().parameters().contains(entryPointer.parameter())) {
                throw new IllegalArgumentException(
                        "entry pointer parameter does not belong to the CPG slice method");
            }
            if (translatedPath != null
                    && (!structure.equals(translatedPath.document().structure())
                            || !slice.method().name().equals(
                                    translatedPath.document().targetFunction()))) {
                throw new IllegalArgumentException(
                        "translated path does not match preceding artifacts");
            }
            if (generatedTestData != null
                    && (!structure.equals(generatedTestData.structure())
                            || !translatedPath.document().entryPointer().equals(
                                    generatedTestData.rootVariable())
                            || !translatedPath.document().targetFunction().equals(
                                    generatedTestData.targetFunction()))) {
                throw new IllegalArgumentException(
                        "generated data does not match preceding artifacts");
            }
            if (mappingResult != null
                    && (!structure.equals(mappingResult.structure())
                            || !generatedTestData.rootVariable().equals(mappingResult.rootVariable())
                            || !generatedTestData.targetFunction().equals(
                                    mappingResult.targetFunction()))) {
                throw new IllegalArgumentException(
                        "mapping result does not match generated data");
            }
        }

        public static Artifacts empty() {
            return new Artifacts(null, null, null, null, null, null, null);
        }

        public boolean complete() {
            return generatedTestData != null;
        }

        public Stage completedStage() {
            if (slice == null) return Stage.NONE;
            if (structure == null) return Stage.SLICE_EXPORT;
            if (extractedPath == null) return Stage.STRUCTURE_EXTRACTION;
            if (entryPointer == null) return Stage.PATH_EXTRACTION;
            if (translatedPath == null) return Stage.ENTRY_POINTER_RESOLUTION;
            if (generatedTestData == null) return Stage.TRANSLATION;
            return Stage.GENERATION;
        }
    }

    public record GeneratedStructureSize(
            int objectCount,
            int scalarFieldCount,
            int pointerFieldCount) {

        public GeneratedStructureSize {
            if (objectCount < 0 || scalarFieldCount < 0 || pointerFieldCount < 0) {
                throw new IllegalArgumentException("generated structure sizes must not be negative");
            }
        }

        public static GeneratedStructureSize from(GeneratedTestData data) {
            Objects.requireNonNull(data, "generated test data");
            int scalarFields = data.objects().stream()
                    .mapToInt(object -> object.scalarFields().size())
                    .sum();
            int pointerFields = data.objects().stream()
                    .mapToInt(object -> object.pointerFields().size())
                    .sum();
            return new GeneratedStructureSize(data.objects().size(), scalarFields, pointerFields);
        }
    }

    private static void requirePrefix(Object value, Object prerequisite, String message) {
        if (value != null && prerequisite == null) throw new IllegalArgumentException(message);
    }

    private static boolean targetMatches(TargetPoint requested, TargetPoint resolved) {
        return requested.function().equals(resolved.function())
                && Path.of(requested.location().file()).toAbsolutePath().normalize().equals(
                        Path.of(resolved.location().file()).toAbsolutePath().normalize())
                && requested.location().line() == resolved.location().line()
                && (requested.location().column() == null
                        || requested.location().column().equals(resolved.location().column()));
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.strip();
    }
}
