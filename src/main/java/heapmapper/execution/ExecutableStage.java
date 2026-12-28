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
import java.util.UUID;

import static heapmapper.execution.ExecutableTestResult.Status;
import static heapmapper.execution.NativeTools.exactLineIndex;
import static heapmapper.execution.NativeTools.sanitizerIndex;

/** Instruments and executes one original C/C++ source in an isolated workspace. */
public final class ExecutableStage {

    static final String MARKER = "HEAP_MAPPER_SOURCE_TARGET_REACHED";
    private static final String MARKER_FUNCTION = "heap_mapper_runtime_target_marker_";

    private final ExecutableTestConfiguration configuration;
    private final ExecutableContractValidator contractValidator =
            new ExecutableContractValidator();
    private final ClangTargetLocator targetLocator = new ClangTargetLocator();

    public ExecutableStage() {
        this(ExecutableTestConfiguration.defaults());
    }

    public ExecutableStage(ExecutableTestConfiguration configuration) {
        this.configuration = Objects.requireNonNull(configuration, "execution configuration");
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
        try {
            if (export != null) export.preparing(point);
            var contract = contractValidator.validate(request);
            Language language = Language.forSource(request.source());
            if (language == Language.CPP
                    && contract.targetOperation() instanceof FreeTarget) {
                throw new UnsupportedExecutionException(
                        "C++ target free is unsupported with new/delete object materialization");
            }
            byte[] original = Files.readAllBytes(request.source());
            String markerSuffix = UUID.randomUUID().toString().replace("-", "");
            String markerToken = MARKER + ":" + markerSuffix;
            String markerFunction = MARKER_FUNCTION + markerSuffix;
            workspace = Files.createTempDirectory("heap-mapper-executable-");

            ProcessResult ast = runProcess(
                    astCommand(
                            request,
                            language,
                            contract.targetOperation() instanceof FreeTarget),
                    workspace,
                    Map.of(),
                    configuration.analysisTimeout());
            if (ast.timedOut()) {
                return result(Status.TIMEOUT, false, null, null, false,
                        "Clang AST analysis timed out", ast.combinedOutput(), "");
            }
            if (ast.outputLimitExceeded() || ast.exitCode() != 0) {
                return result(Status.TEST_FAILURE, false, ast.exitCode(), null, false,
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
                            language);
            Files.writeString(harness, harnessText, StandardCharsets.UTF_8);
            Path executable = workspace.resolve("test-program");
            var environment = configuration.runtimeEnvironment();
            if (export != null) {
                retainWorkspace = true;
                if (!export.publishPrepared(request, original, instrumentedBytes, harnessText, language.extension(),
                        compileCommand(Path.of("source" + language.extension()), harness.getFileName(),
                                executable.getFileName(), language), environment, workspace)) {
                    return result(Status.ARTIFACT_EXPORT_FAILED, false, null, null, false,
                            "prepared bundle could not be published to target directory", "", "");
                }
                retainWorkspace = false;
            }

            build = CompilationStatus.UNKNOWN;
            ProcessResult compilation = runProcess(
                    compileCommand(request.source(), harness, executable, language),
                    workspace,
                    Map.of(),
                    configuration.compilationTimeout());
            String compilerOutput = compilation.combinedOutput();
            if (compilation.timedOut()) {
                return outcome = result(Status.TIMEOUT, false, null, null, false,
                        "instrumented program compilation timed out", compilerOutput, "");
            }
            if (compilation.outputLimitExceeded() || compilation.exitCode() != 0) {
                build = CompilationStatus.FAILED;
                return outcome = result(Status.COMPILE_ERROR, false, compilation.exitCode(), null, false,
                        compilation.outputLimitExceeded()
                                ? "compiler output exceeded the configured limit"
                                : "instrumented program compilation failed",
                        compilerOutput, "");
            }

            build = CompilationStatus.SUCCEEDED;
            if (export != null) export.update(point, build, run, null);
            run = RunStatus.UNKNOWN;
            ProcessResult runtime = runProcess(
                    List.of(executable.toString()), workspace, environment,
                    configuration.executionTimeout());
            String runtimeOutput = runtime.combinedOutput();
            boolean markerReached = containsMarker(runtime.stderr(), markerToken);
            if (runtime.timedOut()) {
                return outcome = result(Status.TIMEOUT, markerReached, null, null, false,
                        "instrumented program execution timed out",
                        compilerOutput, runtimeOutput);
            }
            if (runtime.outputLimitExceeded()) {
                return outcome = result(Status.TEST_FAILURE, markerReached, runtime.exitCode(), null, false,
                        "runtime output exceeded the configured limit",
                        compilerOutput, runtimeOutput);
            }
            run = RunStatus.COMPLETED;
            return outcome = classify(
                    request,
                    contract.targetOperation(),
                    statement.line(),
                    runtime,
                    markerReached,
                    markerToken,
                    compilerOutput,
                    runtimeOutput);
        } catch (UnsupportedExecutionException error) {
            return result(Status.UNSUPPORTED, false, null, null, false,
                    error.getMessage(), "", "");
        } catch (IOException error) {
            return outcome = result(Status.TEST_FAILURE, false, null, null, false,
                    "executable stage I/O failure: " + error.getMessage(), "", "");
        } finally {
            if (export != null && build != CompilationStatus.NOT_ATTEMPTED) export.update(point, build, run, outcome);
            if (workspace != null && !retainWorkspace) deleteRecursively(workspace);
        }
    }

    private ExecutableTestResult classify(
            ExecutableTestRequest request,
            TargetOperation targetOperation,
            int targetLine,
            ProcessResult runtime,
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
            return result(
                    targetCorrelated ? Status.TARGET_ASAN_ERROR : Status.UNRELATED_ASAN_ERROR,
                    markerReached,
                    runtime.exitCode(),
                    actual,
                    expected,
                    targetCorrelated
                            ? "AddressSanitizer reported an error at the target operation"
                            : "AddressSanitizer reported an error not correlated with the target",
                    compilerOutput,
                    runtimeOutput);
        }

        if (markerReached) {
            boolean expectedSafe = request.testData().metadata().replayStatus() == ResultStatus.SAFE
                    && runtime.exitCode() == 0;
            return result(
                    expectedSafe ? Status.TARGET_REACHED : Status.NO_EXPECTED_DIAGNOSTIC,
                    true,
                    runtime.exitCode(),
                    null,
                    expectedSafe,
                    expectedSafe
                            ? "execution reached the target marker without an ASan error"
                            : "execution reached the marker but produced no expected diagnostic",
                    compilerOutput,
                    runtimeOutput);
        }
        if (runtime.exitCode() == 0) {
            return result(Status.TARGET_NOT_REACHED, false, 0, null, false,
                    "program completed without reaching the target marker",
                    compilerOutput, runtimeOutput);
        }
        return result(Status.NO_EXPECTED_DIAGNOSTIC, false, runtime.exitCode(), null, false,
                "program failed without a target marker or AddressSanitizer report",
                compilerOutput, runtimeOutput);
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
            Language language) {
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

    private ProcessResult runProcess(
            List<String> command,
            Path workspace,
            Map<String, String> environment,
            Duration timeout) throws IOException {
        Path stdoutFile = Files.createTempFile(workspace, "stdout-", ".log");
        Path stderrFile = Files.createTempFile(workspace, "stderr-", ".log");
        try {
            var exit = NativeTools.run(command, workspace, environment, timeout,
                    configuration.maxOutputBytes(), stdoutFile, stderrFile);
            return new ProcessResult(
                    exit.code(),
                    Files.readString(stdoutFile, StandardCharsets.UTF_8),
                    Files.readString(stderrFile, StandardCharsets.UTF_8),
                    exit.timedOut(),
                    exit.outputLimitExceeded());
        } finally {
            Files.deleteIfExists(stdoutFile);
            Files.deleteIfExists(stderrFile);
        }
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
                runtimeOutput);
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

    private record ProcessResult(
            int exitCode,
            String stdout,
            String stderr,
            boolean timedOut,
            boolean outputLimitExceeded) {

        String combinedOutput() {
            if (stdout.isBlank()) return stderr;
            if (stderr.isBlank()) return stdout;
            return stdout + System.lineSeparator() + stderr;
        }
    }
}
