package heapmapper;

import heapmapper.execution.ExecutableTestConfiguration;
import heapmapper.execution.NativeTools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Observes an already exported native control, in a workspace private to this invocation. */
final class ReplayCommand {
    static final String USAGE = "heap-mapper replay <package> --output-dir <new-directory> [--compiler <clang>] "
            + "[--compile-timeout-ms <ms>] [--run-timeout-ms <ms>]";
    private static final ExecutableTestConfiguration DEFAULT = ExecutableTestConfiguration.defaults();
    private static final List<String> STAGES = List.of("load", "integrity", "prepare", "compiler_version", "compilation", "execution");
    private final Map<String, Object> report = new LinkedHashMap<>();
    private final Map<String, Long> timings = new LinkedHashMap<>();
    private final Options options;

    private ReplayCommand(Options options) {
        this.options = options;
        report.put("command", "replay");
        report.put("package", options.bundle.toString());
        report.put("compile_timeout_ms", options.compile.toMillis());
        report.put("run_timeout_ms", options.run.toMillis());
        report.put("timings_nanos", timings);
        for (var stage : STAGES) report.put(stage + "_status", "NOT_ATTEMPTED");
        report.put("compilation_exit_code", null);
        report.put("execution_exit_code", null);
        report.put("target_reached", null);
    }

    static int run(String[] args) {
        try {
            return new ReplayCommand(Options.parse(args)).saveObservation();
        } catch (IllegalArgumentException error) {
            System.err.println("heap-mapper: " + error.getMessage() + "\n" + USAGE);
            return 2;
        } catch (IOException | SecurityException error) {
            System.err.println("heap-mapper: replay output: " + error);
            return 1;
        }
    }

    private int saveObservation() throws IOException {
        Path out = options.out;
        // Check before creating even a parent: output must never modify the package.
        if (out.startsWith(options.bundle) || (Files.exists(options.bundle) && out.startsWith(options.bundle.toRealPath())))
            throw new IOException("output overlaps package");
        for (Path p = out; p != null; p = p.getParent())
            if (Files.isSymbolicLink(p)) throw new IOException("symlink in output path");
        Files.createDirectories(out.getParent());
        Files.createDirectory(out); // exclusive reservation, also for failed runs
        Path work = null;
        boolean success = false;
        try {
            for (String log : List.of("compiler.stdout", "compiler.stderr", "execution.stdout", "execution.stderr"))
                Files.createFile(out.resolve(log + ".log"));
            work = Files.createTempDirectory(out, ".work-");
            observe(work);
            success = "TARGET_REACHED".equals(report.get("outcome"));
        } catch (IOException | SecurityException error) {
            report.putIfAbsent("outcome", "TECHNICAL_ERROR");
            report.put("reason", error.toString());
        } finally {
            if (work != null) {
                try (var tree = Files.walk(work)) {
                    for (Path p : tree.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
                } catch (IOException error) {
                    report.put("cleanup_error", error.toString());
                    success = false;
                }
            }
        }
        String json = ReplayPackage.JSON.writeValueAsString(report);
        Path pending = Files.createTempFile(out, ".report-", ".tmp");
        try {
            Files.writeString(pending, json);
            Files.createLink(out.resolve("replay-report.json"), pending);
        } finally { Files.deleteIfExists(pending); }
        System.out.println(json);
        return success ? 0 : 1;
    }

    private void observe(Path work) throws IOException {
        var bundle = stage("load", () -> ReplayPackage.load(options.bundle));
        report.put("package_id", bundle.id());
        report.put("target", bundle.target());
        report.put("language", bundle.language());
        report.put("standard", bundle.standard());
        stage("integrity", () -> {
            var actual = bundle.actualHashes();
            report.put("expected_sha256", bundle.hashes());
            report.put("actual_sha256", actual);
            for (var hash : actual.entrySet()) {
                if (!hash.getValue().equals(bundle.hashes().get(hash.getKey()).textValue()))
                    throw new IOException("SHA-256 mismatch: " + hash.getKey());
            }
            return null;
        });
        String marker = stage("prepare", () -> bundle.prepare(work));
        var argv = NativeTools.compile(options.compiler, bundle.extension().equals(".cpp"), null,
                Path.of("harness" + bundle.extension()), Path.of("test-program"));
        stage("compiler_version", () -> {
            var stdout = work.resolve("version.out");
            var stderr = work.resolve("version.err");
            var exit = NativeTools.run(List.of(options.compiler, "--version"), work, Map.of(), options.compile,
                    DEFAULT.maxOutputBytes(), stdout, stderr);
            recordExit("compiler_version", exit);
            if (exit.code() != 0 || exit.outputLimitExceeded() || exit.timedOut())
                throw new IOException("compiler --version failed: " + excerpt(readLog(stderr)));
            String version = readLog(stdout).strip();
            if (version.isEmpty()) throw new IOException("empty compiler version");
            report.put("compiler_version", excerpt(version));
            return null;
        });
        report.put("compile_argv", argv);
        if (!process("compilation", "compiler", argv, work, options.compile, Map.of())) return;
        var env = DEFAULT.runtimeEnvironment();
        report.put("runtime_environment", env);
        boolean cleanExit = process("execution", "execution", List.of("./test-program"), work, options.run, env);
        String diagnostics = readLog(options.out.resolve("execution.stderr.log"));
        boolean reached = NativeTools.exactLineIndex(diagnostics, marker) >= 0;
        boolean asan = NativeTools.sanitizerIndex(diagnostics) >= 0;
        report.put("target_reached", reached);
        report.put("asan_reported", asan);
        if (asan && (cleanExit || "NONZERO_EXIT".equals(report.get("outcome")))) report.put("outcome", "ASAN_REPORTED");
        else if (cleanExit) report.put("outcome", reached ? "TARGET_REACHED" : "TARGET_NOT_REACHED");
    }

    private boolean process(String name, String log, List<String> argv, Path work, Duration limit,
                            Map<String, String> env) throws IOException {
        var stderr = options.out.resolve(log + ".stderr.log");
        var exit = stage(name, () -> NativeTools.run(argv, work, env, limit, DEFAULT.maxOutputBytes(),
                options.out.resolve(log + ".stdout.log"), stderr));
        recordExit(name, exit);
        report.put(name + "_diagnostic", excerpt(readLog(stderr)));
        if (exit.timedOut() || exit.outputLimitExceeded() || exit.code() != 0) {
            String status = exit.timedOut() ? "TIMEOUT" : exit.outputLimitExceeded() ? "OUTPUT_LIMIT" : "FAILED";
            report.put(name + "_status", status);
            report.put("failed_stage", name);
            report.put("outcome", status.equals("FAILED") ? (name.equals("execution") ? "NONZERO_EXIT" : "COMPILE_ERROR")
                    : name.toUpperCase(java.util.Locale.ROOT) + "_" + status);
            return false;
        }
        return true;
    }

    private void recordExit(String name, NativeTools.Exit exit) {
        report.put(name + "_exit_code", exit.timedOut() ? null : exit.code());
        report.put(name + "_timed_out", exit.timedOut());
    }

    private <T> T stage(String name, Action<T> action) throws IOException {
        long start = System.nanoTime();
        try {
            T value = action.run();
            report.put(name + "_status", "SUCCEEDED");
            return value;
        } catch (IOException | SecurityException error) {
            report.put(name + "_status", "FAILED");
            report.put("failed_stage", name);
            report.put("outcome", switch (name) {
                case "load", "prepare" -> "PACKAGE_ERROR";
                case "integrity" -> "INTEGRITY_MISMATCH";
                default -> "TECHNICAL_ERROR";
            });
            throw error;
        } finally { timings.put(name, System.nanoTime() - start); }
    }

    @FunctionalInterface private interface Action<T> { T run() throws IOException; }
    private static String readLog(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
    private static String excerpt(String value) { return value.substring(0, Math.min(800, value.length())); }

    private record Options(Path bundle, Path out, String compiler, Duration compile, Duration run) {
        static Options parse(String[] args) {
            Path bundle = null, out = null;
            String compiler = DEFAULT.compiler();
            Duration compile = DEFAULT.compilationTimeout(), run = DEFAULT.executionTimeout();
            var seen = new HashSet<String>();
            for (int i = 0; i < args.length; i++) {
                String key = args[i];
                if (!key.startsWith("--")) {
                    if (bundle != null || key.isBlank()) throw new IllegalArgumentException("expected one package");
                    bundle = Path.of(key).toAbsolutePath().normalize();
                    continue;
                }
                if (!seen.add(key) || ++i == args.length || args[i].isBlank() || args[i].startsWith("--"))
                    throw new IllegalArgumentException("duplicate option or missing value: " + key);
                String value = args[i];
                switch (key) {
                    case "--output-dir" -> out = Path.of(value).toAbsolutePath().normalize();
                    case "--compiler" -> compiler = value.contains("/") ? Path.of(value).toAbsolutePath().normalize().toString() : value;
                    case "--compile-timeout-ms" -> compile = duration(value);
                    case "--run-timeout-ms" -> run = duration(value);
                    default -> throw new IllegalArgumentException("unknown replay option " + key);
                }
            }
            if (bundle == null || out == null || out.getParent() == null) throw new IllegalArgumentException("package and new output directory required");
            return new Options(bundle, out, compiler, compile, run);
        }

        private static Duration duration(String value) {
            long ms = Long.parseLong(value);
            if (ms < 1 || ms > 86_400_000) throw new IllegalArgumentException("timeout must be 1..86400000 ms");
            return Duration.ofMillis(ms);
        }
    }
}
