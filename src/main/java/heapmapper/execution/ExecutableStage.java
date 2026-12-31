package heapmapper.execution;

import heapmapper.execution.ExecutableContractValidator.FreeTarget;
import heapmapper.execution.ExecutableContractValidator.TargetOperation;
import heapmapper.generator.GeneratedTestData;
import heapmapper.model.ResultStatus;
import heapmapper.model.ViolationKind;
import heapmapper.pipeline.SourceTargetExecutionResult.CompilationStatus;
import heapmapper.pipeline.SourceTargetExecutionResult.RunStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

import static heapmapper.execution.ExecutableTestResult.Status;
import static heapmapper.execution.NativeTools.exactLineIndex;
import static heapmapper.execution.NativeTools.sanitizerIndex;

/** Instruments and executes one original C/C++ source in an isolated workspace. */
public final class ExecutableStage {

    static final String MARKER = "HEAP_MAPPER_SOURCE_TARGET_REACHED";
    private static final String MARKER_FUNCTION = "heap_mapper_runtime_target_marker_";

    private final ExecutableTestConfiguration configuration;
    private final LeakCheckMode leakCheckMode;
    private final LeakSanitizerAvailability availability = new LeakSanitizerAvailability();
    private final ExecutableContractValidator contractValidator =
            new ExecutableContractValidator();
    private final ClangTargetLocator targetLocator = new ClangTargetLocator();

    public ExecutableStage() {
        this(ExecutableTestConfiguration.defaults(), LeakCheckMode.OFF);
    }

    public ExecutableStage(ExecutableTestConfiguration configuration) {
        this(configuration, LeakCheckMode.OFF);
    }

    public ExecutableStage(ExecutableTestConfiguration configuration, LeakCheckMode leakCheckMode) {
        this.configuration = Objects.requireNonNull(configuration, "execution configuration");
        this.leakCheckMode = Objects.requireNonNull(leakCheckMode, "leak check mode");
    }

    public ExecutableTestResult execute(ExecutableTestRequest request) {
        return execute(request, null);
    }

    public ExecutableTestResult execute(ExecutableTestRequest request, ControlArtifactExport export) {
        Objects.requireNonNull(request, "executable test request");
        Path workspace = null;
        boolean retainWorkspace = false;
        var point = request.slice().target().point();
        CompilationStatus build = CompilationStatus.NOT_ATTEMPTED;
        RunStatus run = RunStatus.NOT_ATTEMPTED;
        ExecutableTestResult outcome = null;
        LeakCheckResult[] leak = {LeakCheckResult.NOT_REQUESTED};
        try {
            if (export != null) export.preparing(point);
            var contract = contractValidator.validate(request);
            Language language = Language.forSource(request.source());
            if (language == Language.CPP
                    && contract.targetOperation() instanceof FreeTarget) {
                throw new UnsupportedExecutionException(
                        "C++ target free is unsupported with new/delete object materialization");
            }
            leak[0] = pendingLeak(request, language);
            byte[] original = Files.readAllBytes(request.source());
            String markerSuffix = UUID.randomUUID().toString().replace("-", "");
            String markerToken = MARKER + ":" + markerSuffix;
            String markerFunction = MARKER_FUNCTION + markerSuffix;
            workspace = Files.createTempDirectory("heap-mapper-executable-");

            if (pending(leak[0])) {
                var probe = availability.check(configuration, workspace);
                leak[0] = leak[0].withAvailability(probe);
                if (!probe.available()) {
                    leak[0] = leak[0].withStatus(LeakCheckStatus.UNAVAILABLE, false,
                            LeakSanitizerCheck.unavailable(probe));
                }
            }
            boolean leakActive = pending(leak[0]);
            NativeTools.Captured ast = runProcess(
                    astCommand(
                            request,
                            language,
                            contract.targetOperation() instanceof FreeTarget),
                    workspace,
                    Map.of(),
                    configuration.analysisTimeout());
            if (ast.timedOut()) {
                leak[0] = notRun(leak[0], LeakCheckStatus.INCOMPLETE,
                        "the test program was not built: Clang AST analysis timed out");
                return result(leak[0], Status.TIMEOUT, false, null, null, false,
                        "Clang AST analysis timed out", ast.combinedOutput(), "");
            }
            if (ast.outputLimitExceeded() || ast.code() != 0) {
                leak[0] = notRun(leak[0], LeakCheckStatus.INCOMPLETE,
                        "the test program was not built: Clang AST analysis failed");
                return result(leak[0], Status.TEST_FAILURE, false, ast.code(), null, false,
                        ast.outputLimitExceeded()
                                ? "Clang AST output exceeded the configured limit"
                                : "Clang AST analysis failed",
                        ast.combinedOutput(), "");
            }

            var statement = targetLocator.locate(
                    ast.stdout(), original, contract,
                    request.slice().target().point().location());
            Path instrumented = workspace.resolve("instrumented" + language.extension());
            byte[] instrumentedBytes = instrument(
                    original,
                    statement.insertionOffset(),
                    request.source(),
                    markerFunction);
            Files.write(instrumented, instrumentedBytes);
            Path harness = workspace.resolve("harness" + language.extension());
            String harnessText = buildHarness(
                            request.testData(),
                            instrumented.getFileName(),
                            statement.pointeeType(),
                            markerFunction,
                            markerToken,
                            language,
                            pending(leak[0]) ? leakCheckMode.ownership() : InputOwnership.UNSPECIFIED);
            Files.writeString(harness, harnessText, StandardCharsets.UTF_8);
            Path executable = workspace.resolve("test-program");
            var environment = configuration.runtimeEnvironment(leakActive);
            if (export != null) {
                retainWorkspace = true;
                if (!export.publishPrepared(request, original, instrumentedBytes, harnessText, language.extension(),
                        compileCommand(Path.of("source" + language.extension()), harness.getFileName(),
                                executable.getFileName(), language), environment, workspace)) {
                    leak[0] = notRun(leak[0], LeakCheckStatus.INCOMPLETE,
                            "the test program was not built: the control bundle was not published");
                    return result(leak[0], Status.ARTIFACT_EXPORT_FAILED, false, null, null, false,
                            "prepared bundle could not be published to target directory", "", "");
                }
                retainWorkspace = false;
            }

            build = CompilationStatus.UNKNOWN;
            NativeTools.Captured compilation = runProcess(
                    compileCommand(request.source(), harness, executable, language),
                    workspace,
                    Map.of(),
                    configuration.compilationTimeout());
            String compilerOutput = compilation.combinedOutput();
            if (compilation.timedOut()) {
                leak[0] = notRun(leak[0], LeakCheckStatus.INCOMPLETE,
                        "the test program was not built: compilation timed out");
                return outcome = result(leak[0], Status.TIMEOUT, false, null, null, false,
                        "instrumented program compilation timed out", compilerOutput, "");
            }
            if (compilation.outputLimitExceeded() || compilation.code() != 0) {
                build = CompilationStatus.FAILED;
                leak[0] = notRun(leak[0], LeakCheckStatus.INCOMPLETE,
                        "the test program was not built: compilation failed");
                return outcome = result(leak[0], Status.COMPILE_ERROR, false, compilation.code(), null, false,
                        compilation.outputLimitExceeded()
                                ? "compiler output exceeded the configured limit"
                                : "instrumented program compilation failed",
                        compilerOutput, "");
            }

            build = CompilationStatus.SUCCEEDED;
            if (export != null) export.update(point, build, run, null);
            run = RunStatus.UNKNOWN;
            NativeTools.Captured runtime = runProcess(
                    List.of(executable.toString()), workspace, environment,
                    configuration.executionTimeout());
            String runtimeOutput = runtime.combinedOutput();
            boolean markerReached = containsMarker(runtime.stderr(), markerToken);
            var runtimeExit = new NativeTools.Exit(runtime.code(), runtime.timedOut(),
                    runtime.outputLimitExceeded());
            leak[0] = pending(leak[0])
                    ? LeakSanitizerCheck.evaluate(leak[0], leak[0].availability(), markerReached, runtimeExit, runtimeOutput)
                    : leak[0].ended(markerReached, runtime.code(), runtime.timedOut(),
                            runtime.outputLimitExceeded());
            if (runtime.timedOut()) {
                return outcome = result(leak[0], Status.TIMEOUT, markerReached, null, null, false,
                        "instrumented program execution timed out",
                        compilerOutput, runtimeOutput);
            }
            if (runtime.outputLimitExceeded()) {
                return outcome = result(leak[0], Status.TEST_FAILURE, markerReached, runtime.code(), null, false,
                        "runtime output exceeded the configured limit",
                        compilerOutput, runtimeOutput);
            }
            run = RunStatus.COMPLETED;
            return outcome = classify(
                    leak[0],
                    request,
                    contract.targetOperation(),
                    statement.line(),
                    runtime,
                    markerReached,
                    markerToken,
                    compilerOutput,
                    runtimeOutput);
        } catch (UnsupportedExecutionException error) {
            leak[0] = unsupported(leak[0], error.getMessage());
            return result(leak[0], Status.UNSUPPORTED, false, null, null, false,
                    error.getMessage(), "", "");
        } catch (IOException error) {
            leak[0] = notRun(leak[0], LeakCheckStatus.TECHNICAL_FAILURE,
                    "executable stage I/O failure: " + error.getMessage());
            return outcome = result(leak[0], Status.TEST_FAILURE, false, null, null, false,
                    "executable stage I/O failure: " + error.getMessage(), "", "");
        } finally {
            if (export != null && build != CompilationStatus.NOT_ATTEMPTED) export.update(point, build, run, outcome);
            if (workspace != null && !retainWorkspace) deleteRecursively(workspace);
        }
    }

    private ExecutableTestResult classify(
            LeakCheckResult leak,
            ExecutableTestRequest request,
            TargetOperation targetOperation,
            int targetLine,
            NativeTools.Captured runtime,
            boolean markerReached,
            String markerToken,
            String compilerOutput,
            String runtimeOutput) {
        String diagnostics = runtime.stderr();
        int markerIndex = exactLineIndex(diagnostics, markerToken);
        int sanitizerIndex = sanitizerIndex(diagnostics);
        boolean sanitizer = sanitizerIndex >= 0;
        ViolationKind actual = sanitizer ? sanitizerKind(diagnostics) : null;
        if (sanitizer) {
            boolean targetCorrelated = markerIndex >= 0
                    && markerIndex < sanitizerIndex
                    && primaryFrameMatches(
                            diagnostics, sanitizerIndex, request.source(), targetLine,
                            targetOperation);
            boolean expected = targetCorrelated
                    && request.testData().metadata().replayStatus() == ResultStatus.VIOLATION
                    && actual == request.testData().metadata().replayViolationKind();
            return result(leak,
                    targetCorrelated ? Status.TARGET_ASAN_ERROR : Status.UNRELATED_ASAN_ERROR,
                    markerReached,
                    runtime.code(),
                    actual,
                    expected,
                    targetCorrelated
                            ? "AddressSanitizer reported an error at the target operation"
                            : "AddressSanitizer reported an error not correlated with the target",
                    compilerOutput,
                    runtimeOutput);
        }

        if (markerReached) {
            boolean leakReported = leak.status() == LeakCheckStatus.REPORTED;
            boolean expectedSafe = request.testData().metadata().replayStatus() == ResultStatus.SAFE
                    && (runtime.code() == 0 || leakReported);
            return result(leak,
                    expectedSafe ? Status.TARGET_REACHED : Status.NO_EXPECTED_DIAGNOSTIC,
                    true,
                    runtime.code(),
                    null,
                    expectedSafe,
                    expectedSafe
                            ? (leakReported
                                    ? "execution reached the target marker without an ASan error; LeakSanitizer reported leaks, see leak_check"
                                    : "execution reached the target marker without an ASan error")
                            : "execution reached the marker but produced no expected diagnostic",
                    compilerOutput,
                    runtimeOutput);
        }
        if (runtime.code() == 0) {
            return result(leak, Status.TARGET_NOT_REACHED, false, 0, null, false,
                    "program completed without reaching the target marker",
                    compilerOutput, runtimeOutput);
        }
        return result(leak, Status.NO_EXPECTED_DIAGNOSTIC, false, runtime.code(), null, false,
                "program failed without a target marker or AddressSanitizer report",
                compilerOutput, runtimeOutput);
    }

    private LeakCheckResult pendingLeak(ExecutableTestRequest request, Language language) {
        if (!leakCheckMode.requested()) return LeakCheckResult.NOT_REQUESTED;
        InputOwnership ownership = leakCheckMode.ownership();
        List<String> released = List.copyOf(new TreeSet<>(request.releasedInputObjects()));
        LeakCheckResult pending = LeakCheckResult.pending(ownership, released);
        if (ownership == InputOwnership.FUNCTION_OWNED) {
            return pending.refused(LeakRefusalReason.FUNCTION_OWNED_UNSUPPORTED,
                    "FUNCTION_OWNED is not supported in this version: in the probes of the leak check"
                            + " LeakSanitizer did not report an unreleased input object while references to it"
                            + " remained in the stack of the harness or of the called function, so no statement"
                            + " about the input objects is possible for this contract");
        }
        if (ownership == InputOwnership.HARNESS_OWNED && !released.isEmpty()) {
            return pending.refused(LeakRefusalReason.PATH_RELEASES_INPUT,
                    "HARNESS_OWNED contradicts the model: the contract says that the function does not release"
                            + " input objects during the whole call, and the modelled path up to the target releases "
                            + released);
        }
        if (ownership == InputOwnership.HARNESS_OWNED && language == Language.CPP) {
            return pending.refused(LeakRefusalReason.CPP_TARGET,
                    "HARNESS_OWNED is supported for C targets only; the C++ harness already deletes "
                            + "every input object after the call");
        }
        return pending;
    }

    private static boolean pending(LeakCheckResult leak) {
        return leak.requested() && leak.status() == LeakCheckStatus.TECHNICAL_FAILURE;
    }

    private static LeakCheckResult notRun(LeakCheckResult pending, LeakCheckStatus status, String diagnostic) {
        if (!pending.requested()) return LeakCheckResult.NOT_REQUESTED;
        if (pending.status() == LeakCheckStatus.UNAVAILABLE) return pending;
        return pending.withStatus(status, false, diagnostic);
    }

    private static LeakCheckResult unsupported(LeakCheckResult pending, String diagnostic) {
        if (!pending.requested()) return LeakCheckResult.NOT_REQUESTED;
        if (pending.status() == LeakCheckStatus.NOT_APPLICABLE) return pending;
        return pending.refused(LeakRefusalReason.EXECUTION_UNSUPPORTED,
                "execution is unsupported, so the leak check was not run: " + diagnostic);
    }

    private List<String> astCommand(
            ExecutableTestRequest request,
            Language language,
            boolean completeAst) {
        var command = new ArrayList<String>();
        command.add(configuration.compiler());
        addLanguageFlags(command, language);
        command.add("-fno-pie");
        command.add("-fsanitize=address");
        command.add("-fsyntax-only");
        command.add("-Xclang");
        command.add("-ast-dump=json");
        if (!completeAst) {
            command.add("-Xclang");
            command.add("-ast-dump-filter=" + request.slice().method().name());
        }
        if (request.source().getParent() != null) {
            command.add("-iquote");
            command.add(request.source().getParent().toString());
        }
        command.add(request.source().toString());
        return command;
    }

    private List<String> compileCommand(
            Path original,
            Path harness,
            Path executable,
            Language language) {
        return NativeTools.compile(configuration.compiler(), language == Language.CPP, original.getParent(), harness, executable);
    }

    private static void addLanguageFlags(List<String> command, Language language) {
        if (language == Language.CPP) command.add("--driver-mode=g++");
        command.add(language.standardFlag());
    }

    private static byte[] instrument(
            byte[] source,
            int offset,
            Path original,
            String markerFunction) {
        String escapedPath = original.toString()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");
        byte[] prefix = ("void " + markerFunction + "(void);\n#line 1 \""
                + escapedPath + "\"\n").getBytes(StandardCharsets.UTF_8);
        byte[] marker = (markerFunction + "(); ").getBytes(StandardCharsets.UTF_8);
        try {
            var output = new ByteArrayOutputStream(prefix.length + source.length + marker.length);
            output.write(prefix);
            output.write(source, 0, offset);
            output.write(marker);
            output.write(source, offset, source.length - offset);
            return output.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String buildHarness(
            GeneratedTestData data,
            Path instrumented,
            String type,
            String markerFunction,
            String markerToken,
            Language language,
            InputOwnership ownership) {
        String includePath = instrumented.toString()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");
        var code = new StringBuilder();
        code.append("#include <stdio.h>\n");
        if (language == Language.C) code.append("#include <stdlib.h>\n");
        code
                .append("#include \"").append(includePath).append("\"\n\n")
                .append("void ").append(markerFunction).append("(void) {\n")
                .append("    fputs(\"").append(markerToken).append("\\n\", stderr);\n")
                .append("    fflush(stderr);\n}\n\nint main(void) {\n");

        for (GeneratedTestData.HeapObject object : data.objects()) {
            if (language == Language.CPP) {
                code.append("    ").append(type).append(" *").append(object.id())
                        .append(" = new ").append(type).append("{};\n");
            } else {
                code.append("    ").append(type).append(" *").append(object.id())
                        .append(" = (").append(type).append(" *)malloc(sizeof(")
                        .append(type).append("));\n")
                        .append("    if (").append(object.id())
                        .append(" == NULL) return 2;\n");
            }
        }
        for (GeneratedTestData.HeapObject object : data.objects()) {
            for (Map.Entry<String, GeneratedTestData.ScalarValue> field
                    : object.scalarFields().entrySet()) {
                code.append("    ").append(object.id()).append("->")
                        .append(field.getKey()).append(" = ")
                        .append(field.getValue().value()).append(";\n");
            }
            for (Map.Entry<String, GeneratedTestData.PointerValue> field
                    : object.pointerFields().entrySet()) {
                code.append("    ").append(object.id()).append("->")
                        .append(field.getKey()).append(" = ")
                        .append(pointerExpression(field.getValue(), language)).append(";\n");
            }
        }
        code.append("    ").append(data.targetFunction()).append('(')
                .append(pointerExpression(data.root(), language)).append(");\n");
        if (language == Language.C && ownership == InputOwnership.HARNESS_OWNED) {
            for (int index = data.objects().size() - 1; index >= 0; index--) {
                code.append("    free(").append(data.objects().get(index).id()).append(");\n");
            }
        }
        if (language == Language.CPP) {
            for (GeneratedTestData.HeapObject object : data.objects()) {
                code.append("    delete ").append(object.id()).append(";\n");
            }
        }
        code.append("    return 0;\n}\n");
        return code.toString();
    }

    private static String pointerExpression(
            GeneratedTestData.PointerValue pointer, Language language) {
        return pointer instanceof GeneratedTestData.ObjectReference reference
                ? reference.objectId()
                : language == Language.CPP ? "nullptr" : "NULL";
    }

    private NativeTools.Captured runProcess(
            List<String> command,
            Path workspace,
            Map<String, String> environment,
            Duration timeout) throws IOException {
        return NativeTools.runCaptured(command, workspace, environment, timeout, configuration.maxOutputBytes());
    }

    private static boolean containsMarker(String stderr, String markerToken) {
        return exactLineIndex(stderr, markerToken) >= 0;
    }

    private static boolean primaryFrameMatches(
            String diagnostics,
            int sanitizerIndex,
            Path source,
            int line,
            TargetOperation targetOperation) {
        String location = source + ":" + line + ":";
        boolean freeTarget = targetOperation instanceof FreeTarget;
        boolean sawFrame = false;
        for (String reportLine : diagnostics.substring(sanitizerIndex).split("\\R")) {
            String stripped = reportLine.stripLeading();
            if (stripped.startsWith("#")) {
                sawFrame = true;
                if (freeTarget && stripped.contains(source + ":")) {
                    return stripped.contains(location);
                }
                if (!freeTarget && stripped.startsWith("#0 ")) {
                    return stripped.contains(location);
                }
            } else if (sawFrame && stripped.isBlank()) {
                break;
            }
        }
        return false;
    }

    private static ViolationKind sanitizerKind(String output) {
        String normalized = output.toLowerCase(Locale.ROOT);
        if (normalized.contains("stack-use-after-scope")
                || normalized.contains("use-after-scope")) {
            return ViolationKind.USE_AFTER_SCOPE_EXIT;
        }
        if (normalized.contains("heap-use-after-free")
                || normalized.contains("use-after-free")) {
            return ViolationKind.USE_AFTER_FREE;
        }
        if (normalized.contains("double-free")
                || normalized.contains("attempting double-free")) {
            return ViolationKind.DOUBLE_FREE;
        }
        if (normalized.contains("null pointer")
                || normalized.contains("address 0x000000000000")
                || normalized.contains("zero page")) {
            return ViolationKind.NULL_DEREFERENCE;
        }
        return null;
    }

    private static ExecutableTestResult result(
            LeakCheckResult leak,
            Status status,
            boolean markerReached,
            Integer exitCode,
            ViolationKind actual,
            boolean expected,
            String diagnostic,
            String compilerOutput,
            String runtimeOutput) {
        return new ExecutableTestResult(
                status,
                markerReached,
                exitCode,
                actual,
                expected,
                diagnostic,
                compilerOutput,
                runtimeOutput,
                leak);
    }

    private static void deleteRecursively(Path directory) {
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // A failed cleanup must not replace the executable-stage result.
                }
            });
        } catch (IOException ignored) {
            // A failed cleanup must not replace the executable-stage result.
        }
    }

    private enum Language {
        C(".c", "-std=c11"),
        CPP(".cpp", "-std=c++17");

        private final String extension;
        private final String standardFlag;

        Language(String extension, String standardFlag) {
            this.extension = extension;
            this.standardFlag = standardFlag;
        }

        String extension() {
            return extension;
        }

        String standardFlag() {
            return standardFlag;
        }

        static Language forSource(Path source) {
            String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.endsWith(".c")) return C;
            if (name.endsWith(".cc") || name.endsWith(".cpp") || name.endsWith(".cxx")) {
                return CPP;
            }
            throw new UnsupportedExecutionException(
                    "only .c, .cc, .cpp, and .cxx sources are supported");
        }
    }
}
