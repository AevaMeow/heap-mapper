package heapmapper.pipeline;

import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.TargetPoint;
import heapmapper.execution.ExecutableStage;
import heapmapper.execution.ExecutableTestRequest;
import heapmapper.execution.ExecutableTestResult;
import heapmapper.model.LifetimeState;
import heapmapper.model.MappingResult;
import heapmapper.model.MemoryObject;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import heapmapper.pipeline.SourceTargetExecutionResult.CompilationStatus;
import heapmapper.pipeline.SourceTargetExecutionResult.DiagnosticCorrelation;
import heapmapper.pipeline.SourceTargetExecutionResult.PathVerificationStatus;
import heapmapper.pipeline.SourceTargetExecutionResult.RunStatus;
import heapmapper.pipeline.SourceTargetExecutionResult.SanitizerStatus;
import heapmapper.pipeline.SourceTargetExecutionResult.Status;
import heapmapper.pipeline.SourceTargetExecutionResult.TargetReachStatus;
import heapmapper.pipeline.SourceTargetExecutionResult.TargetResult;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;

/** Executes only successfully generated source targets while preserving batch isolation. */
public final class SourceTargetExecutionOrchestrator {

    @FunctionalInterface
    public interface Executor {
        ExecutableTestResult execute(ExecutableTestRequest request);
    }

    @FunctionalInterface
    interface RequestFactory {
        ExecutableTestRequest create(SourceTargetBatchResult.TargetResult preparation);
    }

    private final Executor executor;
    private final RequestFactory requestFactory;

    public SourceTargetExecutionOrchestrator() {
        this(new ExecutableStage()::execute, SourceTargetExecutionOrchestrator::createRequest);
    }

    public SourceTargetExecutionOrchestrator(Executor executor) {
        this(executor, SourceTargetExecutionOrchestrator::createRequest);
    }

    SourceTargetExecutionOrchestrator(Executor executor, RequestFactory requestFactory) {
        this.executor = Objects.requireNonNull(executor, "executable-stage executor");
        this.requestFactory = Objects.requireNonNull(requestFactory, "executable request factory");
    }

    public SourceTargetExecutionResult process(SourceTargetBatchResult batch) {
        Objects.requireNonNull(batch, "source target batch result");
        var results = new ArrayList<TargetResult>(batch.entries().size());
        for (SourceTargetBatchResult.TargetResult preparation : batch.entries()) {
            results.add(process(preparation));
        }
        return new SourceTargetExecutionResult(results);
    }

    private TargetResult process(SourceTargetBatchResult.TargetResult preparation) {
        if (preparation.status() != SourceTargetBatchResult.Status.GENERATED) {
            return skipped(preparation);
        }

        long started = System.nanoTime();
        ExecutableTestRequest request;
        try {
            request = Objects.requireNonNull(
                    requestFactory.create(preparation), "executable test request");
        } catch (RuntimeException error) {
            return executed(
                    preparation,
                    failure("executable request creation failed", error),
                    elapsed(started));
        }

        ExecutableTestResult execution;
        try {
            execution = Objects.requireNonNull(
                    executor.execute(request), "executable-stage result");
        } catch (RuntimeException error) {
            execution = failure("executable-stage invocation failed", error);
        }
        return executed(preparation, execution, elapsed(started));
    }

    private static ExecutableTestRequest createRequest(
            SourceTargetBatchResult.TargetResult preparation) {
        CpgSlice slice = preparation.artifacts().slice();
        Path source = Path.of(slice.target().point().location().file());
        return new ExecutableTestRequest(
                source, slice, preparation.artifacts().generatedTestData(),
                releasedInputObjects(preparation));
    }

    private static Set<String> releasedInputObjects(SourceTargetBatchResult.TargetResult preparation) {
        MappingResult mapping = preparation.artifacts().mappingResult();
        if (mapping == null) return Set.of();
        Map<Integer, String> identifiers = new HashMap<>();
        preparation.artifacts().generatedTestData().metadata().witnessPseudoAddresses()
                .forEach((objectId, address) -> identifiers.put(address, objectId));
        Set<String> released = new TreeSet<>();
        mapping.inputStructure().keySet().forEach(address -> {
            MemoryObject current = mapping.object(address);
            if (current != null && current.lifetime() == LifetimeState.EXPIRED
                    && identifiers.get(address) != null) {
                released.add(identifiers.get(address));
            }
        });
        return released;
    }

    private static ExecutableTestResult failure(String diagnostic, RuntimeException error) {
        String message = error.getMessage() == null
                ? error.getClass().getSimpleName()
                : error.getClass().getSimpleName() + ": " + error.getMessage();
        return new ExecutableTestResult(
                ExecutableTestResult.Status.TEST_FAILURE,
                false,
                null,
                null,
                false,
                diagnostic + ": " + message,
                "",
                "");
    }

    private static TargetResult skipped(SourceTargetBatchResult.TargetResult preparation) {
        return new TargetResult(
                targetId(preparation),
                preparation.target(),
                preparation,
                Status.SKIPPED,
                CompilationStatus.NOT_ATTEMPTED,
                RunStatus.NOT_ATTEMPTED,
                TargetReachStatus.NOT_ATTEMPTED,
                PathVerificationStatus.NOT_ATTEMPTED,
                SanitizerStatus.NOT_ATTEMPTED,
                DiagnosticCorrelation.NOT_ATTEMPTED,
                null,
                Duration.ZERO);
    }

    private static TargetResult executed(
            SourceTargetBatchResult.TargetResult preparation,
            ExecutableTestResult execution,
            Duration executionTime) {
        return new TargetResult(
                targetId(preparation),
                preparation.target(),
                preparation,
                status(execution.status()),
                compilationStatus(execution.status()),
                runStatus(execution.status()),
                targetReachStatus(execution),
                PathVerificationStatus.PATH_NOT_VERIFIED,
                sanitizerStatus(execution.status()),
                diagnosticCorrelation(execution.status()),
                execution,
                executionTime);
    }

    private static String targetId(SourceTargetBatchResult.TargetResult preparation) {
        if (preparation.artifacts().slice() != null) {
            return preparation.artifacts().slice().target().nodeId();
        }
        TargetPoint target = preparation.target();
        String column = target.location().column() == null
                ? "*"
                : target.location().column().toString();
        return target.function() + "@" + target.location().file() + ":"
                + target.location().line() + ":" + column;
    }

    private static Status status(ExecutableTestResult.Status status) {
        return switch (status) {
            case TARGET_REACHED, TARGET_NOT_REACHED, TARGET_ASAN_ERROR,
                    UNRELATED_ASAN_ERROR, NO_EXPECTED_DIAGNOSTIC -> Status.EXECUTED;
            case UNSUPPORTED -> Status.UNSUPPORTED;
            case ARTIFACT_EXPORT_FAILED, COMPILE_ERROR, TIMEOUT, TEST_FAILURE -> Status.TECHNICAL_FAILURE;
        };
    }

    private static CompilationStatus compilationStatus(ExecutableTestResult.Status status) {
        return switch (status) {
            case TARGET_REACHED, TARGET_NOT_REACHED, TARGET_ASAN_ERROR,
                    UNRELATED_ASAN_ERROR, NO_EXPECTED_DIAGNOSTIC -> CompilationStatus.SUCCEEDED;
            case COMPILE_ERROR -> CompilationStatus.FAILED;
            case UNSUPPORTED, ARTIFACT_EXPORT_FAILED -> CompilationStatus.NOT_ATTEMPTED;
            case TIMEOUT, TEST_FAILURE -> CompilationStatus.UNKNOWN;
        };
    }

    private static RunStatus runStatus(ExecutableTestResult.Status status) {
        return switch (status) {
            case TARGET_REACHED, TARGET_NOT_REACHED, TARGET_ASAN_ERROR,
                    UNRELATED_ASAN_ERROR, NO_EXPECTED_DIAGNOSTIC -> RunStatus.COMPLETED;
            case UNSUPPORTED, ARTIFACT_EXPORT_FAILED, COMPILE_ERROR -> RunStatus.NOT_ATTEMPTED;
            case TIMEOUT, TEST_FAILURE -> RunStatus.UNKNOWN;
        };
    }

    private static TargetReachStatus targetReachStatus(ExecutableTestResult result) {
        if (result.markerReached()) return TargetReachStatus.REACHED;
        return switch (result.status()) {
            case TARGET_NOT_REACHED -> TargetReachStatus.NOT_REACHED;
            case UNRELATED_ASAN_ERROR, NO_EXPECTED_DIAGNOSTIC ->
                    TargetReachStatus.NOT_OBSERVED;
            case TARGET_REACHED, TARGET_ASAN_ERROR -> TargetReachStatus.UNKNOWN;
            case UNSUPPORTED, ARTIFACT_EXPORT_FAILED, COMPILE_ERROR -> TargetReachStatus.NOT_ATTEMPTED;
            case TIMEOUT, TEST_FAILURE -> TargetReachStatus.UNKNOWN;
        };
    }

    private static SanitizerStatus sanitizerStatus(ExecutableTestResult.Status status) {
        return switch (status) {
            case TARGET_ASAN_ERROR, UNRELATED_ASAN_ERROR -> SanitizerStatus.REPORTED;
            case TARGET_REACHED, TARGET_NOT_REACHED, NO_EXPECTED_DIAGNOSTIC ->
                    SanitizerStatus.NOT_REPORTED;
            case UNSUPPORTED, ARTIFACT_EXPORT_FAILED, COMPILE_ERROR -> SanitizerStatus.NOT_ATTEMPTED;
            case TIMEOUT, TEST_FAILURE -> SanitizerStatus.UNKNOWN;
        };
    }

    private static DiagnosticCorrelation diagnosticCorrelation(
            ExecutableTestResult.Status status) {
        return switch (status) {
            case TARGET_ASAN_ERROR -> DiagnosticCorrelation.MATCHED_TARGET;
            case UNRELATED_ASAN_ERROR -> DiagnosticCorrelation.NOT_MATCHED_TARGET;
            case TARGET_REACHED, TARGET_NOT_REACHED, NO_EXPECTED_DIAGNOSTIC ->
                    DiagnosticCorrelation.NO_DIAGNOSTIC;
            case UNSUPPORTED, ARTIFACT_EXPORT_FAILED, COMPILE_ERROR -> DiagnosticCorrelation.NOT_ATTEMPTED;
            case TIMEOUT, TEST_FAILURE -> DiagnosticCorrelation.UNKNOWN;
        };
    }

    private static Duration elapsed(long started) {
        return Duration.ofNanos(Math.max(0L, System.nanoTime() - started));
    }
}
