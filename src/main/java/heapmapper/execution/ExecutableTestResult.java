package heapmapper.execution;

import heapmapper.model.ViolationKind;

import java.util.Objects;

/** A conservative classification of original-source execution. */
public record ExecutableTestResult(
        Status status,
        boolean markerReached,
        Integer exitCode,
        ViolationKind sanitizerViolationKind,
        boolean expectedDiagnosticMatched,
        String diagnostic,
        String compilerOutput,
        String runtimeOutput) {

    public enum Status {
        TARGET_REACHED,
        TARGET_NOT_REACHED,
        TARGET_ASAN_ERROR,
        UNRELATED_ASAN_ERROR,
        NO_EXPECTED_DIAGNOSTIC,
        UNSUPPORTED,
        ARTIFACT_EXPORT_FAILED,
        COMPILE_ERROR,
        TIMEOUT,
        TEST_FAILURE
    }

    public ExecutableTestResult {
        Objects.requireNonNull(status, "executable test status");
        Objects.requireNonNull(diagnostic, "executable test diagnostic");
        Objects.requireNonNull(compilerOutput, "compiler output");
        Objects.requireNonNull(runtimeOutput, "runtime output");
    }
}
