package heapmapper.cpg;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Frontend-neutral facts about the variable declarations of one translation unit. */
public record DeclarationFacts(
        Status status,
        String tool,
        String diagnostic,
        Duration elapsed,
        List<Declaration> declarations,
        List<Block> blocks) {

    public static final DeclarationFacts NONE = new DeclarationFacts(
            Status.UNAVAILABLE, "none", "no declaration facts were requested", Duration.ZERO, List.of());

    public DeclarationFacts(
            Status status,
            String tool,
            String diagnostic,
            Duration elapsed,
            List<Declaration> declarations) {
        this(status, tool, diagnostic, elapsed, declarations, List.of());
    }

    public record Block(
            String function,
            Integer startLine,
            Integer startColumn,
            Integer endLine,
            Integer endColumn) {

        public Block {
            Objects.requireNonNull(function, "block function");
        }

        public boolean located() {
            return startLine != null && startColumn != null && endLine != null && endColumn != null;
        }
    }

    public enum Status {
        AVAILABLE,
        UNAVAILABLE,
        COMPILE_ERROR,
        LAUNCH_ERROR,
        TIMEOUT,
        OUTPUT_LIMIT,
        INVALID_AST,
        UNSUPPORTED_AST
    }

    public enum Kind {
        LOCAL,
        PARAMETER
    }

    public enum Storage {
        AUTOMATIC,
        STATIC,
        EXTERN,
        UNSUPPORTED,
        UNKNOWN
    }

    /**
     * {@code addressTaken} is false only when the Clang AST of the translation unit shows no address-of operator
     * ({@code &} or {@code __builtin_addressof}) whose operand mentions the variable; a declaration built without
     * this knowledge, or one the AST does not identify by id, keeps the conservative value {@code true}.
     */
    public record Declaration(
            String function,
            Kind kind,
            String name,
            String type,
            Storage storage,
            boolean initialized,
            boolean addressTaken,
            Integer line,
            Integer column,
            Integer startLine,
            Integer startColumn) {

        public Declaration(
                String function,
                Kind kind,
                String name,
                String type,
                Storage storage,
                boolean initialized,
                Integer line,
                Integer column,
                Integer startLine,
                Integer startColumn) {
            this(function, kind, name, type, storage, initialized, true,
                    line, column, startLine, startColumn);
        }

        public Declaration {
            Objects.requireNonNull(function, "declaration function");
            Objects.requireNonNull(kind, "declaration kind");
            Objects.requireNonNull(name, "declaration name");
            Objects.requireNonNull(type, "declaration type");
            Objects.requireNonNull(storage, "declaration storage");
        }
    }

    public record Match(Declaration declaration, boolean ambiguous) {

        public static final Match NONE = new Match(null, false);

        public boolean found() {
            return declaration != null;
        }
    }

    public DeclarationFacts {
        Objects.requireNonNull(status, "declaration facts status");
        Objects.requireNonNull(tool, "declaration facts tool");
        Objects.requireNonNull(diagnostic, "declaration facts diagnostic");
        Objects.requireNonNull(elapsed, "declaration facts elapsed time");
        declarations = List.copyOf(Objects.requireNonNull(declarations, "declarations"));
        blocks = List.copyOf(Objects.requireNonNull(blocks, "blocks"));
    }

    public boolean available() {
        return status == Status.AVAILABLE;
    }

    public boolean technicalFailure() {
        return status != Status.AVAILABLE && status != Status.UNAVAILABLE;
    }

    /** Finds the local declared under a name on a line of a function; never picks one of several. */
    public Match match(String function, String name, Integer line, Integer column) {
        if (status != Status.AVAILABLE || line == null) return Match.NONE;
        List<Declaration> candidates = declarations.stream()
                .filter(declaration -> declaration.kind() == Kind.LOCAL)
                .filter(declaration -> declaration.function().equals(function)
                        && declaration.name().equals(name)
                        && (line.equals(declaration.line()) || line.equals(declaration.startLine())))
                .toList();
        if (candidates.size() == 1) return new Match(candidates.getFirst(), false);
        if (candidates.size() > 1 && column != null) {
            List<Declaration> exact = candidates.stream()
                    .filter(declaration -> line.equals(declaration.line()) && column.equals(declaration.column()))
                    .toList();
            if (exact.size() == 1) return new Match(exact.getFirst(), false);
        }
        return candidates.isEmpty() ? Match.NONE : new Match(null, true);
    }
}
