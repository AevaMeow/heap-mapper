package heapmapper.execution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Local Clang toolchain and bounded Linux processes, independent of input generation. */
public final class NativeTools {
    private NativeTools() {}

    public static List<String> compile(String compiler, boolean cpp, Path includes, Path harness, Path binary) {
        var argv = new ArrayList<String>();
        argv.add(compiler);
        if (cpp) argv.add("--driver-mode=g++");
        argv.addAll(List.of(cpp ? "-std=c++17" : "-std=c11", "-O0", "-g", "-Wall", "-Wextra",
                "-fno-omit-frame-pointer", "-fno-pie", "-no-pie", "-fsanitize=address", "-fno-sanitize-recover=all"));
        if (includes != null) argv.addAll(List.of("-iquote", includes.toString()));
        argv.addAll(List.of(harness.toString(), "-o", binary.toString()));
        return List.copyOf(argv);
    }

    public record Exit(int code, boolean timedOut, boolean outputLimitExceeded) {}

    public record Captured(int code, String stdout, String stderr, boolean timedOut, boolean outputLimitExceeded) {

        public String combinedOutput() {
            if (stdout.isBlank()) return stderr;
            if (stderr.isBlank()) return stdout;
            return stdout + System.lineSeparator() + stderr;
        }
    }

    public static Captured runCaptured(
            List<String> command,
            Path directory,
            Map<String, String> environment,
            Duration timeout,
            long maxBytes) throws IOException {
        Path stdoutFile = Files.createTempFile(directory, "stdout-", ".log");
        Path stderrFile = Files.createTempFile(directory, "stderr-", ".log");
        try {
            Exit exit = run(command, directory, environment, timeout, maxBytes, stdoutFile, stderrFile);
            return new Captured(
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

    public static int exactLineIndex(String output, String value) {
        int offset = 0;
        for (String line : output.split("\\R", -1)) {
            if (line.strip().equals(value)) return offset;
            offset += line.length() + 1;
        }
        return -1;
    }

    public static int sanitizerIndex(String output) {
        String normalized = output.toLowerCase(Locale.ROOT);
        int error = normalized.indexOf("error: addresssanitizer:");
        int deadly = normalized.indexOf("addresssanitizer:deadlysignal");
        if (error < 0) return deadly;
        return deadly < 0 ? error : Math.min(error, deadly);
    }

    public static Exit run(List<String> command, Path cwd, Map<String, String> environment,
                           Duration timeout, long maxBytes, Path stdout, Path stderr) throws IOException {
        var argv = new ArrayList<>(List.of("/bin/sh", "-c",
                "ulimit -t \"$1\"; ulimit -f \"$2\"; shift 2; exec setsid \"$@\"", "heap-mapper-process",
                Long.toString(Math.max(1, (timeout.toMillis() + 999) / 1000)),
                Long.toString(Math.max(2, (maxBytes + 511) / 512))));
        argv.addAll(command);
        var builder = new ProcessBuilder(argv).directory(cwd.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
        builder.environment().putAll(environment);
        var process = builder.start();
        boolean finished;
        try {
            process.getOutputStream().close();
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("process interrupted", error);
        } finally {
            killGroup(process.pid());
            if (process.isAlive()) {
                process.destroyForcibly();
                try { process.waitFor(2, TimeUnit.SECONDS); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            }
        }
        return new Exit(finished ? process.exitValue() : 124, !finished,
                Files.size(stdout) >= maxBytes || Files.size(stderr) >= maxBytes);
    }

    private static void killGroup(long pid) {
        try {
            new ProcessBuilder("/bin/kill", "-KILL", "--", "-" + pid)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start().waitFor(2, TimeUnit.SECONDS);
        } catch (IOException ignored) {
            // The group may already have exited.
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
