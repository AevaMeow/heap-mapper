package heapmapper.execution;

import java.util.Locale;
import java.util.Objects;

/** Optional experimental mode of the executable stage: LeakSanitizer and the ownership of input objects. */
public record LeakCheckMode(boolean requested, InputOwnership ownership) {

    public static final LeakCheckMode OFF = new LeakCheckMode(false, InputOwnership.UNSPECIFIED);

    public LeakCheckMode {
        Objects.requireNonNull(ownership, "input ownership");
    }

    public boolean harnessReleasesInputs() {
        return ownership == InputOwnership.HARNESS_OWNED;
    }

    public static InputOwnership ownership(String value) {
        return switch (value.toUpperCase(Locale.ROOT)) {
            case "UNSPECIFIED" -> InputOwnership.UNSPECIFIED;
            case "HARNESS_OWNED" -> InputOwnership.HARNESS_OWNED;
            case "FUNCTION_OWNED" -> InputOwnership.FUNCTION_OWNED;
            default -> throw new IllegalArgumentException(
                    "unsupported --input-ownership '" + value
                            + "'; expected UNSPECIFIED, HARNESS_OWNED or FUNCTION_OWNED");
        };
    }
}
