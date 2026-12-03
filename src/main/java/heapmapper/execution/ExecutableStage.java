package heapmapper.execution;

import heapmapper.execution.ExecutableContractValidator.FreeTarget;
import heapmapper.execution.ExecutableContractValidator.TargetOperation;
import heapmapper.generator.GeneratedTestData;
import heapmapper.model.ResultStatus;
import heapmapper.model.ViolationKind;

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
import java.util.concurrent.TimeUnit;

import static heapmapper.execution.ExecutableTestResult.Status;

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
        Objects.requireNonNull(request, "executable test request");
        Path workspace = null;
        try {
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
            Files.write(instrumented, instrument(
                    original,
                    statement.insertionOffset(),
                    request.source(),
                    markerFunction));
            Path harness = workspace.resolve("harness" + language.extension());
            Files.writeString(
                    harness,
                    buildHarness(
                            request.testData(),
                            instrumented,
                            statement.pointeeType(),
                            markerFunction,
                            markerToken,
                            language),
                    StandardCharsets.UTF_8);
            Path executable = workspace.resolve("test-program");

            ProcessResult compilation = runProcess(
                    compileCommand(request.source(), harness, executable, language),
                    workspace,
                    Map.of(),
                    configuration.compilationTimeout());
            String compilerOutput = compilation.combinedOutput();
            if (compilation.timedOut()) {
                return result(Status.TIMEOUT, false, null, null, false,
                        "instrumented program compilation timed out", compilerOutput, "");
            }
            if (compilation.outputLimitExceeded() || compilation.exitCode() != 0) {
                return result(Status.COMPILE_ERROR, false, compilation.exitCode(), null, false,
                        compilation.outputLimitExceeded()
                                ? "compiler output exceeded the configured limit"
                                : "instrumented program compilation failed",
                        compilerOutput, "");
            }

            ProcessResult runtime = runProcess(
                    List.of(executable.toString()),
                    workspace,
                    Map.of("ASAN_OPTIONS",
                            "detect_leaks=0:halt_on_error=1:abort_on_error=1:symbolize=1:"
                                    + "hard_rss_limit_mb="
                                    + Math.max(1, configuration.memoryLimitBytes()
                                            / (1024 * 1024))),
                    configuration.executionTimeout());
            String runtimeOutput = runtime.combinedOutput();
            boolean markerReached = containsMarker(runtime.stderr(), markerToken);
            if (runtime.timedOut()) {
                return result(Status.TIMEOUT, markerReached, null, null, false,
                        "instrumented program execution timed out",
                        compilerOutput, runtimeOutput);
            }
            if (runtime.outputLimitExceeded()) {
                return result(Status.TEST_FAILURE, markerReached, runtime.exitCode(), null, false,
                        "runtime output exceeded the configured limit",
                        compilerOutput, runtimeOutput);
            }
            return classify(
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
            return result(Status.TEST_FAILURE, false, null, null, false,
                    "executable stage I/O failure: " + error.getMessage(), "", "");
        } finally {
            if (workspace != null) deleteRecursively(workspace);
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
        var command = new ArrayList<String>();
        command.add(configuration.compiler());
        addLanguageFlags(command, language);
        command.add("-O0");
        command.add("-g");
        command.add("-Wall");
        command.add("-Wextra");
        command.add("-fno-omit-frame-pointer");
        command.add("-fno-pie");
        command.add("-no-pie");
        command.add("-fsanitize=address");
        command.add("-fno-sanitize-recover=all");
        if (original.getParent() != null) {
            command.add("-iquote");
            command.add(original.getParent().toString());
        }
        command.add(harness.toString());
        command.add("-o");
        command.add(executable.toString());
        return command;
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
            long cpuSeconds = Math.max(1, (timeout.toMillis() + 999) / 1000);
            long fileBlocks = Math.max(2, (configuration.maxOutputBytes() + 511) / 512);
            var limitedCommand = new ArrayList<String>();
            limitedCommand.add("/bin/sh");
            limitedCommand.add("-c");
            limitedCommand.add("ulimit -t \"$1\"; ulimit -f \"$2\"; "
                    + "shift 2; exec setsid \"$@\"");
            limitedCommand.add("heap-mapper-process");
            limitedCommand.add(Long.toString(cpuSeconds));
            limitedCommand.add(Long.toString(fileBlocks));
            limitedCommand.addAll(command);

            ProcessBuilder builder = new ProcessBuilder(limitedCommand);
            builder.directory(workspace.toFile());
            builder.redirectOutput(stdoutFile.toFile());
            builder.redirectError(stderrFile.toFile());
            builder.environment().putAll(environment);
            Process process = builder.start();
            long processGroup = process.pid();
            boolean finished;
            try {
                finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                killProcessGroup(processGroup);
                process.destroyForcibly();
                throw new IOException("process interrupted", error);
            }
            int exitCode;
            if (!finished) {
                killProcessGroup(processGroup);
                process.destroyForcibly();
                waitAfterDestroy(process);
                exitCode = 124;
            } else {
                exitCode = process.exitValue();
                killProcessGroup(processGroup);
            }
            long stdoutSize = Files.size(stdoutFile);
            long stderrSize = Files.size(stderrFile);
            boolean outputLimit = stdoutSize >= configuration.maxOutputBytes()
                    || stderrSize >= configuration.maxOutputBytes();
            return new ProcessResult(
                    exitCode,
                    Files.readString(stdoutFile, StandardCharsets.UTF_8),
                    Files.readString(stderrFile, StandardCharsets.UTF_8),
                    !finished,
                    outputLimit);
        } finally {
            Files.deleteIfExists(stdoutFile);
            Files.deleteIfExists(stderrFile);
        }
    }

    private static void killProcessGroup(long processGroup) {
        try {
            Process killer = new ProcessBuilder(
                    "/bin/kill", "-KILL", "--", "-" + processGroup)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            killer.waitFor(2, TimeUnit.SECONDS);
        } catch (IOException ignored) {
            // The process group may already be empty.
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private static void waitAfterDestroy(Process process) {
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean containsMarker(String stderr, String markerToken) {
        return exactLineIndex(stderr, markerToken) >= 0;
    }

    private static int exactLineIndex(String output, String value) {
        int offset = 0;
        for (String line : output.split("\\R", -1)) {
            if (line.strip().equals(value)) return offset;
            offset += line.length() + 1;
        }
        return -1;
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

    private static int sanitizerIndex(String output) {
        String normalized = output.toLowerCase(Locale.ROOT);
        int error = normalized.indexOf("error: addresssanitizer:");
        int deadly = normalized.indexOf("addresssanitizer:deadlysignal");
        if (error < 0) return deadly;
        if (deadly < 0) return error;
        return Math.min(error, deadly);
    }

    private static ViolationKind sanitizerKind(String output) {
        String normalized = output.toLowerCase(Locale.ROOT);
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
