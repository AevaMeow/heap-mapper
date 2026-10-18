package heapmapper.frontend;

import heapmapper.cpg.CpgSlice;

import java.util.Objects;

public sealed interface SourceAnalysisResult
        permits SourceAnalysisResult.Success, SourceAnalysisResult.Unsupported {

    record Success(CpgSlice slice) implements SourceAnalysisResult {

        public Success {
            Objects.requireNonNull(slice, "CPG slice");
        }
    }

    record Unsupported(String reasonCode, String reason) implements SourceAnalysisResult {

        public Unsupported {
            requireText(reasonCode, "unsupported reason code");
            requireText(reason, "unsupported reason");
        }
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
