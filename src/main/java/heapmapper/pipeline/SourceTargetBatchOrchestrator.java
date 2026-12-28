package heapmapper.pipeline;

import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.DeclarationFacts;
import heapmapper.cpg.TargetPoint;
import heapmapper.extractor.CpgPathExtractor;
import heapmapper.extractor.CpgStructureExtractor;
import heapmapper.extractor.CpgToPathTranslator;
import heapmapper.extractor.EntryPointerResolution;
import heapmapper.extractor.EntryPointerResolutionException;
import heapmapper.extractor.EntryPointerSymbolResolver;
import heapmapper.extractor.ExtractedCpgPath;
import heapmapper.extractor.ExtractedPath;
import heapmapper.extractor.UnsupportedCpgPathException;
import heapmapper.extractor.UnsupportedCpgStructureException;
import heapmapper.extractor.UnsupportedCpgTranslationException;
import heapmapper.frontend.JoernSliceBatchResult;
import heapmapper.frontend.SourceLanguage;
import heapmapper.generator.GeneratedTestDataGenerator;
import heapmapper.generator.TestDataGenerationResult;
import heapmapper.model.AllocationFamily;
import heapmapper.model.StructureModel;
import heapmapper.pipeline.SourceTargetBatchResult.Artifacts;
import heapmapper.pipeline.SourceTargetBatchResult.GeneratedStructureSize;
import heapmapper.pipeline.SourceTargetBatchResult.Stage;
import heapmapper.pipeline.SourceTargetBatchResult.Status;
import heapmapper.pipeline.SourceTargetBatchResult.TargetResult;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;

/** Runs the existing single-target generation pipeline independently for each slice. */
public final class SourceTargetBatchOrchestrator {

    private final CpgStructureExtractor structureExtractor = new CpgStructureExtractor();
    private final CpgPathExtractor pathExtractor = new CpgPathExtractor();
    private final EntryPointerSymbolResolver entryPointerResolver =
            new EntryPointerSymbolResolver();
    private final CpgToPathTranslator translator = new CpgToPathTranslator();
    private final GeneratedTestDataGenerator generator = new GeneratedTestDataGenerator();
    private final DeclarationFactsSource declarationFacts;

    public SourceTargetBatchOrchestrator() {
        this(source -> DeclarationFacts.NONE);
    }

    public SourceTargetBatchOrchestrator(DeclarationFactsSource declarationFacts) {
        this.declarationFacts = Objects.requireNonNull(declarationFacts, "declaration facts source");
    }

    public SourceTargetBatchResult process(JoernSliceBatchResult batch) {
        Objects.requireNonNull(batch, "Joern slice batch result");
        var results = new ArrayList<TargetResult>(batch.entries().size());
        for (JoernSliceBatchResult.Entry entry : batch.entries()) {
            results.add(process(entry));
        }
        return new SourceTargetBatchResult(results);
    }

    private TargetResult process(JoernSliceBatchResult.Entry entry) {
        long started = System.nanoTime();
        if (entry instanceof JoernSliceBatchResult.Failure failure) {
            Status status = failure.kind() == JoernSliceBatchResult.FailureKind.UNSUPPORTED
                    ? Status.UNSUPPORTED
                    : Status.TECHNICAL_FAILURE;
            return failure(
                    failure.target(), status, Stage.NONE, Stage.SLICE_EXPORT,
                    failure.reasonCode(), failure.diagnostic(), Artifacts.empty(), started);
        }

        var success = (JoernSliceBatchResult.Success) entry;
        TargetPoint target = success.target();
        CpgSlice slice = success.slice();
        Artifacts artifacts = artifacts(slice, null, null, null, null);

        StructureModel structure;
        try {
            structure = structureExtractor.extract(slice);
            artifacts = artifacts(slice, structure, null, null, null);
        } catch (UnsupportedCpgStructureException unsupported) {
            return failure(target, Status.UNSUPPORTED, Stage.SLICE_EXPORT,
                    Stage.STRUCTURE_EXTRACTION, unsupported.reasonCode(),
                    unsupported.getMessage(), artifacts, started);
        } catch (RuntimeException technical) {
            return unexpected(target, Stage.SLICE_EXPORT, Stage.STRUCTURE_EXTRACTION,
                    technical, artifacts, started);
        }

        ExtractedCpgPath extracted;
        DeclarationFacts facts;
        try {
            facts = declarationFacts(slice);
            extracted = pathExtractor.extract(slice, facts);
            artifacts = artifacts(slice, structure, extracted, null, null);
        } catch (UnsupportedCpgPathException unsupported) {
            return failure(target, Status.UNSUPPORTED, Stage.STRUCTURE_EXTRACTION,
                    Stage.PATH_EXTRACTION, unsupported.reasonCode(),
                    unsupported.getMessage(), artifacts, started);
        } catch (IOException technical) {
            return unexpected(target, Stage.STRUCTURE_EXTRACTION, Stage.PATH_EXTRACTION,
                    new IllegalStateException("declaration facts could not be read: "
                            + technical.getMessage(), technical), artifacts, started);
        } catch (RuntimeException technical) {
            return unexpected(target, Stage.STRUCTURE_EXTRACTION, Stage.PATH_EXTRACTION,
                    technical, artifacts, started);
        }

        EntryPointerResolution entryPointer;
        try {
            entryPointer = entryPointerResolver.resolve(slice, extracted);
            artifacts = artifacts(slice, structure, extracted, entryPointer, null);
        } catch (EntryPointerResolutionException failure) {
            Status status = failure.category()
                    == EntryPointerResolutionException.Category.UNSUPPORTED
                    ? Status.UNSUPPORTED
                    : Status.TECHNICAL_FAILURE;
            return failure(target, status, Stage.PATH_EXTRACTION,
                    Stage.ENTRY_POINTER_RESOLUTION, failure.reasonCode(),
                    failure.getMessage(), artifacts, started);
        } catch (RuntimeException technical) {
            return unexpected(target, Stage.PATH_EXTRACTION, Stage.ENTRY_POINTER_RESOLUTION,
                    technical, artifacts, started);
        }

        ExtractedPath translated;
        try {
            translated = translator.translate(extracted, structure, entryPointer.symbolId(), facts);
            artifacts = artifacts(slice, structure, extracted, entryPointer, translated);
        } catch (UnsupportedCpgTranslationException failure) {
            Status status = technicalTranslationFailure(failure)
                    ? Status.TECHNICAL_FAILURE
                    : Status.UNSUPPORTED;
            return failure(target, status, Stage.ENTRY_POINTER_RESOLUTION,
                    Stage.TRANSLATION, failure.reasonCode(), failure.getMessage(),
                    artifacts, started);
        } catch (RuntimeException technical) {
            return unexpected(target, Stage.ENTRY_POINTER_RESOLUTION, Stage.TRANSLATION,
                    technical, artifacts, started);
        }

        TestDataGenerationResult generation;
        try {
            generation = generator.generate(translated, inputFamily(slice));
        } catch (RuntimeException technical) {
            return unexpected(target, Stage.TRANSLATION, Stage.GENERATION,
                    technical, artifacts, started);
        }

        if (generation instanceof TestDataGenerationResult.Failure failure) {
            return failure(target, status(failure.status()), Stage.TRANSLATION, Stage.GENERATION,
                    failure.reasonCode(), failure.diagnostic(), artifacts, started);
        }

        var generated = (TestDataGenerationResult.Success) generation;
        var complete = new Artifacts(
                slice, structure, extracted, entryPointer, translated,
                generated.testData(), generated.mapping());
        return new TargetResult(
                target,
                Status.GENERATED,
                Stage.GENERATION,
                null,
                null,
                null,
                complete,
                elapsed(started),
                GeneratedStructureSize.from(generated.testData()));
    }

    private static Artifacts artifacts(
            CpgSlice slice,
            StructureModel structure,
            ExtractedCpgPath extracted,
            EntryPointerResolution entryPointer,
            ExtractedPath translated) {
        return new Artifacts(
                slice, structure, extracted, entryPointer, translated, null, null);
    }

    private static TargetResult unexpected(
            TargetPoint target,
            Stage lastSuccessful,
            Stage failed,
            RuntimeException error,
            Artifacts artifacts,
            long started) {
        String message = error.getMessage() == null
                ? error.getClass().getSimpleName()
                : error.getClass().getSimpleName() + ": " + error.getMessage();
        return failure(target, Status.TECHNICAL_FAILURE, lastSuccessful, failed,
                "UNEXPECTED_EXCEPTION", message, artifacts, started);
    }

    private static AllocationFamily inputFamily(CpgSlice slice) {
        return SourceLanguage.detect(Path.of(slice.method().location().file()))
                .inputAllocationFamily();
    }

    private DeclarationFacts declarationFacts(CpgSlice slice) throws IOException {
        return declarationFacts.declarationFacts(Path.of(slice.method().location().file()));
    }

    static Status status(TestDataGenerationResult.Status generation) {
        return switch (generation) {
            case UNSAT -> Status.UNSAT;
            case UNSUPPORTED_SEMANTICS, MISSING_WITNESS, INCOMPLETE_INITIAL_STATE ->
                    Status.UNSUPPORTED;
            case INVALID_WITNESS -> Status.TECHNICAL_FAILURE;
            case SUCCESS -> throw new IllegalStateException(
                    "generation failure must not have SUCCESS status");
        };
    }

    private static TargetResult failure(
            TargetPoint target,
            Status status,
            Stage lastSuccessful,
            Stage failed,
            String reasonCode,
            String diagnostic,
            Artifacts artifacts,
            long started) {
        return new TargetResult(
                target, status, lastSuccessful, failed, reasonCode, diagnostic,
                artifacts, elapsed(started), null);
    }

    private static boolean technicalTranslationFailure(
            UnsupportedCpgTranslationException failure) {
        return failure.reason() == UnsupportedCpgTranslationException.Reason.INCONSISTENT_PATH_DATA;
    }

    private static Duration elapsed(long started) {
        return Duration.ofNanos(Math.max(0L, System.nanoTime() - started));
    }
}
