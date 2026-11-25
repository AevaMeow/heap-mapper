package heapmapper.frontend;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Timing evidence for one temporary Joern CPG session. */
public record JoernSessionMetrics(Duration cpgBuildTime, List<ExportTiming> exports) {

    public enum ExportKind {
        DISCOVERY,
        OPERATION_FLOW,
        TARGET_SLICE
    }

    public enum Outcome {
        SUCCESS,
        FAILURE
    }

    public JoernSessionMetrics {
        Objects.requireNonNull(cpgBuildTime, "CPG build time");
        exports = List.copyOf(Objects.requireNonNull(exports, "Joern export timings"));
    }

    public record ExportTiming(
            long sequence,
            ExportKind kind,
            Path source,
            Duration elapsed,
            Outcome outcome) {

        public ExportTiming {
            if (sequence < 1) throw new IllegalArgumentException("export sequence must be positive");
            Objects.requireNonNull(kind, "Joern export kind");
            source = Objects.requireNonNull(source, "Joern export source")
                    .toAbsolutePath().normalize();
            Objects.requireNonNull(elapsed, "Joern export elapsed time");
            Objects.requireNonNull(outcome, "Joern export outcome");
        }
    }
}
