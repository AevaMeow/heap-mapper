package heapmapper.execution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Decides once per session whether LeakSanitizer can be used: the control program is compiled, linked and run
 * with the flags and the environment of a real test program. Nothing outside the child processes is changed.
 */
public final class LeakSanitizerAvailability {

    public enum Status {
        AVAILABLE,
        COMPILER_MISSING,
        UNSUPPORTED_FLAGS,
        RUNTIME_LIBRARY_MISSING,
        LINK_ERROR,
        COMPILE_ERROR,
        START_ERROR,
        TOOL_UNAVAILABLE,
        CONTROL_FAILED,
        TIMEOUT
    }

    public record Probe(Status status, String detail) {
        public Probe {
            Objects.requireNonNull(status, "availability status");
            Objects.requireNonNull(detail, "availability detail");
        }

        public boolean available() {
            return status == Status.AVAILABLE;
        }
    }

    static final String CONTROL_SOURCE = """
            #include <stdlib.h>

            int main(void) {
                unsigned char *block = (unsigned char *)malloc(64);
                if (block == NULL) return 2;
                block[0] = 1;
                if (block[0] != 1) return 3;
                free(block);
                return 0;
            }
            """;
    static final String CONTROL_NAME = "leak-check-control";

    private static final Pattern SANITIZER_RUNTIME = Pattern.compile(
            "(?i)l(?:ib)?clang_rt[\\w.+-]*|lib(?:asan|lsan|ubsan)[\\w.+-]*|-l(?:asan|lsan|ubsan)|__(?:asan|lsan)_\\w+");
    private static final Pattern UNSUPPORTED_FLAG = Pattern.compile(
            "(?i)(?:unsupported|unrecognized|unrecognised|unknown|invalid)[^\n]*sanitize"
                    + "|sanitize[^\n]*(?:unsupported|unrecognized|unrecognised|unknown|invalid)");
    private static final Pattern LINKER = Pattern.compile(
            "(?i)undefined reference|\\bcollect2\\b|\\bld:\\s|linker|relocation|multiple definition"
                    + "|duplicate symbol|\\bcrt\\w*\\.o\\b");
    private static final Pattern LOADER = Pattern.compile(
            "(?i)error while loading shared libraries|cannot open shared object file|exec format error"
                    + "|cannot execute binary file|permission denied|not found");
    private static final int DETAIL_LENGTH = 240;

    private final Map<String, Probe> probes = new HashMap<>();

    public Probe check(ExecutableTestConfiguration configuration, Path workspace) throws IOException {
        String key = String.join(" ", NativeTools.compile(configuration.compiler(), false, null,
                Path.of("control.c"), Path.of("control-program")));
        synchronized (probes) {
            Probe known = probes.get(key);
            if (known != null) return known;
        }
        Probe probe = run(configuration, workspace);
        synchronized (probes) {
            probes.putIfAbsent(key, probe);
            return probes.get(key);
        }
    }

    private Probe run(ExecutableTestConfiguration configuration, Path workspace) throws IOException {
        Path source = workspace.resolve(CONTROL_NAME + ".c");
        Path binary = workspace.resolve(CONTROL_NAME);
        Files.writeString(source, CONTROL_SOURCE, StandardCharsets.UTF_8);
        try {
            NativeTools.Captured compilation = NativeTools.runCaptured(
                    NativeTools.compile(configuration.compiler(), false, null, source, binary),
                    workspace, Map.of(), configuration.compilationTimeout(), configuration.maxOutputBytes());
            Probe failure = compilationFailure(compilation, configuration.compilationTimeout());
            if (failure != null) return failure;
            NativeTools.Captured control = NativeTools.runCaptured(List.of(binary.toString()), workspace,
                    configuration.runtimeEnvironment(true), configuration.executionTimeout(),
                    configuration.maxOutputBytes());
            return controlFailure(control, configuration.executionTimeout());
        } finally {
            Files.deleteIfExists(binary);
            Files.deleteIfExists(source);
        }
    }

    static Probe compilationFailure(NativeTools.Captured compilation, Duration timeout) {
        if (compilation.timedOut()) {
            return new Probe(Status.TIMEOUT, "compiling the control program exceeded " + timeout);
        }
        if (compilation.code() == 0) return null;
        String output = compilation.combinedOutput();
        if (compilation.code() == 126 || compilation.code() == 127) {
            return new Probe(Status.COMPILER_MISSING,
                    "the compiler cannot be started: " + firstLine(output));
        }
        if (compilation.outputLimitExceeded()) {
            return new Probe(Status.COMPILE_ERROR, "the compiler output exceeded the configured limit");
        }
        if (UNSUPPORTED_FLAG.matcher(output).find()) {
            return new Probe(Status.UNSUPPORTED_FLAGS,
                    "the compiler does not accept the sanitizer flags: " + firstLine(output));
        }
        if (SANITIZER_RUNTIME.matcher(output).find()) {
            return new Probe(Status.RUNTIME_LIBRARY_MISSING,
                    "the sanitizer runtime library is not linked: " + firstLine(output));
        }
        if (LINKER.matcher(output).find()) {
            return new Probe(Status.LINK_ERROR, "linking the control program failed: " + firstLine(output));
        }
        return new Probe(Status.COMPILE_ERROR, "compiling the control program failed: " + firstLine(output));
    }

    static Probe controlFailure(NativeTools.Captured control, Duration timeout) {
        if (control.timedOut()) {
            return new Probe(Status.TIMEOUT, "the control program exceeded " + timeout);
        }
        String output = control.combinedOutput();
        if (LeakSanitizerCheck.unsupportedPlatform(output)) {
            return new Probe(Status.TOOL_UNAVAILABLE, "the sanitizer runtime reports: " + firstLine(output));
        }
        if (SANITIZER_RUNTIME.matcher(output).find()) {
            return new Probe(Status.RUNTIME_LIBRARY_MISSING,
                    "the sanitizer runtime library cannot be loaded: " + firstLine(output));
        }
        if (LeakSanitizerCheck.leakReported(output) || LeakSanitizerCheck.otherDiagnostic(output)) {
            return new Probe(Status.TOOL_UNAVAILABLE,
                    "the sanitizer runtime reported an error for the clean control program: " + firstLine(output));
        }
        if (control.outputLimitExceeded()) {
            return new Probe(Status.CONTROL_FAILED, "the control program exceeded the output limit");
        }
        if (control.code() == 126 || control.code() == 127 || LOADER.matcher(output).find()) {
            return new Probe(Status.START_ERROR, "the control program did not start: exit code "
                    + control.code() + detail(output));
        }
        if (control.code() >= 128) {
            return new Probe(Status.START_ERROR,
                    "the control program was terminated by a signal: exit code " + control.code() + detail(output));
        }
        if (control.code() != 0) {
            return new Probe(Status.CONTROL_FAILED,
                    "the control program ended with exit code " + control.code() + detail(output));
        }
        return new Probe(Status.AVAILABLE, "the control program was compiled, linked and run with detect_leaks=1:"
                + " exit code 0, no sanitizer report");
    }

    private static String detail(String output) {
        return output.isBlank() ? "" : "; " + firstLine(output);
    }

    static String firstLine(String output) {
        for (String line : output.split("\\R", -1)) {
            if (!line.isBlank()) {
                String stripped = line.strip();
                return stripped.length() <= DETAIL_LENGTH ? stripped : stripped.substring(0, DETAIL_LENGTH) + "...";
            }
        }
        return "";
    }
}
