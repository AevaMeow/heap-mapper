package heapmapper.frontend;

import heapmapper.model.AllocationFamily;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Supported source-language contracts for one homogeneous Joern session. */
public enum SourceLanguage {
    C(Set.of(".c")),
    CXX17(Set.of(".cc", ".cpp", ".cxx"));

    private static final String SUPPORTED_EXTENSIONS = ".c, .cc, .cpp, .cxx";

    private final Set<String> extensions;

    SourceLanguage(Set<String> extensions) {
        this.extensions = extensions;
    }

    public static SourceLanguage detect(Path source) {
        Path path = Objects.requireNonNull(source, "source path");
        Path fileName = path.getFileName();
        String name = fileName == null ? "" : fileName.toString();
        int separator = name.lastIndexOf('.');
        String extension = separator < 0 ? "" : name.substring(separator);
        for (SourceLanguage language : values()) {
            if (language.extensions.contains(extension)) return language;
        }
        String display = extension.isEmpty() ? "<none>" : extension;
        throw new IllegalArgumentException(
                "unsupported source extension '" + display + "' for " + path
                        + "; expected one of " + SUPPORTED_EXTENSIONS);
    }

    public AllocationFamily inputAllocationFamily() {
        return this == C ? AllocationFamily.MALLOC : AllocationFamily.NEW_SCALAR;
    }

    public static SourceLanguage detect(List<Path> sources) {
        Objects.requireNonNull(sources, "source paths");
        if (sources.isEmpty()) {
            throw new IllegalArgumentException("source language detection requires at least one source");
        }
        Path firstSource = Objects.requireNonNull(sources.getFirst(), "source path");
        SourceLanguage language = detect(firstSource);
        for (int index = 1; index < sources.size(); index++) {
            Path source = Objects.requireNonNull(sources.get(index), "source path");
            SourceLanguage current = detect(source);
            if (current != language) {
                throw new IllegalArgumentException(
                        "mixed source languages are unsupported in one Joern session: "
                                + firstSource + " is " + language + ", but "
                                + source + " is " + current);
            }
        }
        return language;
    }

    static void require(Path source, SourceLanguage expected) {
        SourceLanguage language = Objects.requireNonNull(expected, "source language");
        SourceLanguage detected = detect(source);
        if (detected != language) {
            throw new IllegalArgumentException(
                    "source language does not match its extension: expected " + language
                            + " but detected " + detected + " for " + source);
        }
    }
}
