package heapmapper.execution;

import java.time.Duration;
import java.util.Objects;
import java.util.Map;

/** Local compiler and process limits for one executable-stage invocation. */
public record ExecutableTestConfiguration(
        String compiler,
        Duration analysisTimeout,
        Duration compilationTimeout,
        Duration executionTimeout,
        long maxOutputBytes,
        long memoryLimitBytes) {

    public ExecutableTestConfiguration {
        Objects.requireNonNull(compiler, "compiler");
        if (compiler.isBlank()) throw new IllegalArgumentException("compiler must not be blank");
        requirePositive(analysisTimeout, "analysis timeout");
        requirePositive(compilationTimeout, "compilation timeout");
        requirePositive(executionTimeout, "execution timeout");
        if (maxOutputBytes < 1024) {
            throw new IllegalArgumentException("maximum process output must be at least 1024 bytes");
        }
        if (memoryLimitBytes < 1024 * 1024) {
            throw new IllegalArgumentException("memory limit must be at least one MiB");
        }
    }

    public static ExecutableTestConfiguration defaults() {
        return new ExecutableTestConfiguration(
                "clang",
                Duration.ofSeconds(20),
                Duration.ofSeconds(30),
                Duration.ofSeconds(10),
                8L * 1024 * 1024,
                512L * 1024 * 1024);
    }

    public Map<String, String> runtimeEnvironment() {
        return runtimeEnvironment(false);
    }

    public Map<String, String> runtimeEnvironment(boolean leakCheck) {
        return Map.of("ASAN_OPTIONS", "detect_leaks=" + (leakCheck ? 1 : 0)
                + ":halt_on_error=1:abort_on_error=1:symbolize=1:hard_rss_limit_mb="
                + Math.max(1, memoryLimitBytes / (1024 * 1024)));
    }

    private static void requirePositive(Duration value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(label + " must be positive");
        }
    }
}
