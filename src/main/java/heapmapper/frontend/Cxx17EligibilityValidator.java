package heapmapper.frontend;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/** Classifies target functions from one parsed C++17 translation unit. */
@FunctionalInterface
public interface Cxx17EligibilityValidator {

    TranslationUnit validate(Path source) throws IOException;

    @FunctionalInterface
    interface TranslationUnit {
        Result target(String function);
    }

    sealed interface Result permits Eligible, Unsupported {}

    record Eligible() implements Result {}

    record Unsupported(Reason reason, String diagnostic) implements Result {
        public Unsupported {
            Objects.requireNonNull(reason, "C++17 eligibility reason");
            Objects.requireNonNull(diagnostic, "C++17 eligibility diagnostic");
            if (diagnostic.isBlank()) {
                throw new IllegalArgumentException(
                        "C++17 eligibility diagnostic must not be blank");
            }
            diagnostic = diagnostic.strip();
        }

        public String reasonCode() {
            return reason.name();
        }
    }

    enum Reason {
        INVALID_CXX17_SOURCE,
        TARGET_FUNCTION_NOT_FOUND,
        AMBIGUOUS_TARGET_FUNCTION,
        NAMESPACE_TARGET_UNSUPPORTED,
        FUNCTION_TEMPLATE_UNSUPPORTED,
        MEMBER_FUNCTION_UNSUPPORTED,
        TARGET_SIGNATURE_UNSUPPORTED,
        REFERENCE_UNSUPPORTED,
        SMART_POINTER_UNSUPPORTED,
        ROOT_RECORD_NOT_FOUND,
        AMBIGUOUS_ROOT_RECORD,
        CLASS_UNSUPPORTED,
        USER_CONSTRUCTOR_UNSUPPORTED,
        USER_DESTRUCTOR_UNSUPPORTED,
        INHERITANCE_UNSUPPORTED,
        VIRTUAL_METHOD_UNSUPPORTED,
        RECORD_METHOD_UNSUPPORTED,
        NON_PUBLIC_FIELD_UNSUPPORTED,
        STATIC_FIELD_UNSUPPORTED,
        BIT_FIELD_UNSUPPORTED,
        DEFAULT_MEMBER_INITIALIZER_UNSUPPORTED,
        FIELD_TYPE_UNSUPPORTED,
        SELF_POINTER_FIELD_REQUIRED,
        NON_AGGREGATE_RECORD_UNSUPPORTED,
        NON_TRIVIAL_RECORD_UNSUPPORTED,
        NON_TRIVIAL_DESTRUCTOR_UNSUPPORTED,
        NON_STANDARD_LAYOUT_RECORD_UNSUPPORTED,
        STATIC_LOCAL_UNSUPPORTED,
        CXX_NEW_UNSUPPORTED,
        CXX_DELETE_UNSUPPORTED,
        C_FREE_UNSUPPORTED,
        CXX_OBJECT_CONSTRUCTION_UNSUPPORTED
    }
}
