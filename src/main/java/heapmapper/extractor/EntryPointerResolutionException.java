package heapmapper.extractor;

import java.util.Objects;

/** A typed failure to resolve the single input root supported by the backend. */
public final class EntryPointerResolutionException extends RuntimeException {

    public enum Category {
        UNSUPPORTED,
        TECHNICAL_FAILURE
    }

    public enum Reason {
        NO_ENTRY_POINTER_PARAMETER(Category.UNSUPPORTED),
        ENTRY_POINTER_NOT_REFERENCED(Category.UNSUPPORTED),
        MULTIPLE_ENTRY_POINTER_ORIGINS(Category.UNSUPPORTED),
        UNSUPPORTED_ENTRY_POINTER_DEPTH(Category.UNSUPPORTED),
        AMBIGUOUS_ENTRY_SYMBOL(Category.TECHNICAL_FAILURE),
        INCONSISTENT_SLICE_PATH(Category.TECHNICAL_FAILURE);

        private final Category category;

        Reason(Category category) {
            this.category = category;
        }

        public Category category() {
            return category;
        }
    }

    private final Reason reason;

    public EntryPointerResolutionException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "entry pointer resolution reason");
    }

    public Reason reason() {
        return reason;
    }

    public String reasonCode() {
        return reason.name();
    }

    public Category category() {
        return reason.category();
    }
}
