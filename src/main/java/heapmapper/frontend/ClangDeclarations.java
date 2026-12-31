package heapmapper.frontend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.cpg.DeclarationFacts;
import heapmapper.execution.NativeTools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static heapmapper.cpg.DeclarationFacts.Kind.LOCAL;
import static heapmapper.cpg.DeclarationFacts.Kind.PARAMETER;
import static heapmapper.cpg.DeclarationFacts.Status.*;
import static heapmapper.cpg.DeclarationFacts.Storage.*;

/** Reads the declarations of local variables from Clang's JSON AST of one C file. */
public final class ClangDeclarations implements DeclarationReader {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_MAX_OUTPUT_BYTES = 64L * 1024 * 1024;
    private static final int MAX_DIAGNOSTIC_LENGTH = 4_000;

    private final String compiler;
    private final Duration timeout;
    private final long maxOutputBytes;

    public ClangDeclarations() {
        this("clang", Duration.ofSeconds(30), DEFAULT_MAX_OUTPUT_BYTES);
    }

    public ClangDeclarations(String compiler, Duration timeout, long maxOutputBytes) {
        this.compiler = Objects.requireNonNull(compiler, "Clang executable").strip();
        if (this.compiler.isEmpty()) {
            throw new IllegalArgumentException("Clang executable must not be blank");
        }
        this.timeout = Objects.requireNonNull(timeout, "Clang declaration timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Clang declaration timeout must be positive");
        }
        if (maxOutputBytes < 1024) {
            throw new IllegalArgumentException(
                    "Clang declaration output limit must be at least 1024 bytes");
        }
        this.maxOutputBytes = maxOutputBytes;
    }

    @Override
    public DeclarationFacts read(Path requestedSource) throws IOException {
        Path source = Objects.requireNonNull(requestedSource, "C source")
                .toAbsolutePath().normalize();
        if (!Files.isRegularFile(source)) {
            throw new IOException("C source file does not exist: " + source);
        }
        if (!installed(compiler)) {
            return facts(UNAVAILABLE,
                    "Clang executable '" + compiler + "' was not found", Duration.ZERO);
        }

        Path ast = Files.createTempFile("heap-mapper-c-ast-", ".json");
        Path log = Files.createTempFile("heap-mapper-c-ast-", ".log");
        try {
            long started = System.nanoTime();
            NativeTools.Exit exit;
            try {
                exit = NativeTools.run(command(source), source.getParent(), Map.of(),
                        timeout, maxOutputBytes, ast, log);
            } catch (IOException error) {
                return facts(LAUNCH_ERROR,
                        "failed to run Clang: " + error.getMessage(), elapsed(started));
            }
            Duration elapsed = elapsed(started);
            if (exit.timedOut()) {
                return facts(TIMEOUT, "Clang timed out after " + timeout, elapsed);
            }
            if (exit.outputLimitExceeded()) {
                return facts(OUTPUT_LIMIT,
                        "Clang output exceeded " + maxOutputBytes + " bytes", elapsed);
            }
            if (exit.code() == 126 || exit.code() == 127) {
                return facts(LAUNCH_ERROR, compact(Files.readString(log)), elapsed);
            }
            if (exit.code() != 0) {
                return facts(COMPILE_ERROR, compact(Files.readString(log)), elapsed);
            }
            JsonNode root;
            try {
                root = parseRoot(ast);
            } catch (IOException error) {
                return facts(INVALID_AST, compact(error.getMessage()), elapsed);
            }
            if (!"TranslationUnitDecl".equals(text(root, "kind"))) {
                return facts(UNSUPPORTED_AST,
                        "Clang did not produce a JSON AST root", elapsed);
            }
            byte[] bytes = Files.readAllBytes(source);
            return new DeclarationFacts(AVAILABLE, "Clang AST: " + compiler, "", elapsed,
                    locals(root, source, bytes, addressFacts(root)), blocks(root, source, bytes));
        } finally {
            Files.deleteIfExists(ast);
            Files.deleteIfExists(log);
        }
    }

    private List<String> command(Path source) {
        var command = new ArrayList<String>();
        command.add(compiler);
        command.add("-std=c11");
        command.add("-fsyntax-only");
        command.add("-Xclang");
        command.add("-ast-dump=json");
        command.add("-iquote");
        command.add(source.getParent().toString());
        command.add(source.toString());
        return List.copyOf(command);
    }

    private DeclarationFacts facts(DeclarationFacts.Status status, String diagnostic, Duration elapsed) {
        return new DeclarationFacts(status, "Clang AST: " + compiler,
                compact(diagnostic), elapsed, List.of());
    }

    static boolean installed(String compiler) {
        if (compiler.indexOf('/') >= 0) {
            return Files.isRegularFile(Path.of(compiler));
        }
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String entry : path.split(java.io.File.pathSeparator, -1)) {
            Path directory = entry.isEmpty() ? Path.of(".") : Path.of(entry);
            if (Files.isRegularFile(directory.resolve(compiler))) return true;
        }
        return false;
    }

    private static JsonNode parseRoot(Path ast) throws IOException {
        try (InputStream input = Files.newInputStream(ast)) {
            Iterator<JsonNode> values = JSON.readerFor(JsonNode.class).readValues(input);
            if (!values.hasNext()) throw new IOException("Clang produced an empty AST");
            JsonNode root = values.next();
            if (values.hasNext()) {
                throw new IOException("Clang produced more than one AST root");
            }
            return root;
        } catch (IOException error) {
            throw new IOException("Clang produced an AST that is not valid JSON: "
                    + error.getMessage(), error);
        }
    }

    static List<DeclarationFacts.Declaration> locals(JsonNode root, Path source, byte[] bytes) {
        return locals(root, source, bytes, addressFacts(root));
    }

    static List<DeclarationFacts.Declaration> locals(
            JsonNode root, Path source, byte[] bytes, AddressFacts addressFacts) {
        Walk walk = new Walk();
        walk.visit(root);
        Text text = new Text(bytes);
        var declarations = new ArrayList<DeclarationFacts.Declaration>();
        for (JsonNode node : children(root)) {
            if (!"FunctionDecl".equals(text(node, "kind")) || node.path("isImplicit").asBoolean(false)) {
                continue;
            }
            String function = text(node, "name");
            for (JsonNode child : children(node)) {
                if ("ParmVarDecl".equals(text(child, "kind"))) {
                    declarations.add(declaration(child, walk, source, text, function, PARAMETER, addressFacts));
                } else if ("CompoundStmt".equals(text(child, "kind"))) {
                    collect(child, walk, source, text, function, declarations, addressFacts);
                }
            }
        }
        return List.copyOf(declarations);
    }

    /**
     * What the AST shows about the address-of operator: the ids of the declarations it is applied to anywhere in the
     * translation unit, the names of those operands that carry no declaration id, and whether every operand was
     * read. A declaration whose address fact cannot be established counts as addressed.
     */
    record AddressFacts(Set<String> ids, Set<String> names, boolean complete) {

        static final AddressFacts UNKNOWN = new AddressFacts(Set.of(), Set.of(), false);

        boolean taken(JsonNode declaration) {
            String id = declaration.path("id").asText("");
            if (!complete || id.isEmpty() || ids.contains(id)) return true;
            return !names.isEmpty() && names.contains(declaration.path("name").asText(""));
        }
    }

    static AddressFacts addressFacts(JsonNode root) {
        var ids = new java.util.HashSet<String>();
        var names = new java.util.HashSet<String>();
        collectAddressTaken(root, ids, names);
        return new AddressFacts(Set.copyOf(ids), Set.copyOf(names), true);
    }

    private static void collectAddressTaken(JsonNode node, Set<String> ids, Set<String> names) {
        if (node.isObject()) {
            if (isAddressOf(node)) {
                List<JsonNode> operands = operands(node);
                operands.forEach(operand -> collectReferences(operand, ids, names));
            }
            node.fields().forEachRemaining(field -> collectAddressTaken(field.getValue(), ids, names));
        } else if (node.isArray()) {
            node.forEach(child -> collectAddressTaken(child, ids, names));
        }
    }

    /** The unary {@code &} operator and Clang's {@code __builtin_addressof}, the two ways to obtain a variable address. */
    private static boolean isAddressOf(JsonNode node) {
        if ("UnaryOperator".equals(node.path("kind").asText())) {
            return "&".equals(node.path("opcode").asText()) && !node.path("isPostfix").asBoolean(false);
        }
        if (!"CallExpr".equals(node.path("kind").asText())) return false;
        List<JsonNode> children = children(node);
        if (children.isEmpty()) return false;
        JsonNode callee = children.getFirst();
        while (true) {
            List<JsonNode> inner = children(callee);
            if (inner.isEmpty()) break;
            callee = inner.getFirst();
        }
        return "DeclRefExpr".equals(callee.path("kind").asText())
                && "__builtin_addressof".equals(referenceName(callee));
    }

    /** Clang's JSON AST names a referenced declaration in {@code referencedDecl.name}; a bare {@code name} is accepted too. */
    private static String referenceName(JsonNode reference) {
        String referenced = reference.path("referencedDecl").path("name").asText("");
        return referenced.isEmpty() ? reference.path("name").asText("") : referenced;
    }

    private static List<JsonNode> operands(JsonNode addressOf) {
        List<JsonNode> children = children(addressOf);
        return "CallExpr".equals(addressOf.path("kind").asText())
                ? children.subList(1, children.size()) : children;
    }

    private static void collectReferences(JsonNode node, Set<String> ids, Set<String> names) {
        if (node.isObject()) {
            if ("DeclRefExpr".equals(node.path("kind").asText())) {
                String id = node.path("referencedDecl").path("id").asText("");
                if (id.isEmpty()) {
                    names.add(referenceName(node));
                } else {
                    ids.add(id);
                }
            }
            node.fields().forEachRemaining(field -> collectReferences(field.getValue(), ids, names));
        } else if (node.isArray()) {
            node.forEach(child -> collectReferences(child, ids, names));
        }
    }

    static List<DeclarationFacts.Block> blocks(JsonNode root, Path source, byte[] bytes) {
        Walk walk = new Walk();
        walk.visit(root);
        Text text = new Text(bytes);
        var blocks = new ArrayList<DeclarationFacts.Block>();
        for (JsonNode node : children(root)) {
            if (!"FunctionDecl".equals(text(node, "kind")) || node.path("isImplicit").asBoolean(false)) {
                continue;
            }
            for (JsonNode child : children(node)) {
                if ("CompoundStmt".equals(text(child, "kind"))) {
                    for (JsonNode statement : children(child)) {
                        collectBlocks(statement, walk, source, text, text(node, "name"), blocks);
                    }
                }
            }
        }
        return List.copyOf(blocks);
    }

    private static void collectBlocks(
            JsonNode node,
            Walk walk,
            Path source,
            Text text,
            String function,
            List<DeclarationFacts.Block> blocks) {
        if ("FunctionDecl".equals(text(node, "kind"))) return;
        if ("CompoundStmt".equals(text(node, "kind")) && node.path("range").has("begin")) {
            Position begin = walk.position(node.get("range").get("begin"), source);
            Position end = walk.position(node.get("range").get("end"), source);
            DeclarationFacts.Block block = new DeclarationFacts.Block(
                    function, begin.line(), column(text, begin), end.line(), column(text, end));
            if (block.located()) blocks.add(block);
        }
        for (JsonNode child : children(node)) {
            collectBlocks(child, walk, source, text, function, blocks);
        }
    }

    private static Integer column(Text text, Position position) {
        int index = text.index(position);
        return index < 0 ? null : Integer.valueOf(text.columnOf(index));
    }

    private static void collect(
            JsonNode node,
            Walk walk,
            Path source,
            Text text,
            String function,
            List<DeclarationFacts.Declaration> declarations,
            AddressFacts addressFacts) {
        if ("FunctionDecl".equals(text(node, "kind"))) return;
        if ("VarDecl".equals(text(node, "kind")) && !node.path("isImplicit").asBoolean(false)) {
            declarations.add(declaration(node, walk, source, text, function, LOCAL, addressFacts));
        }
        for (JsonNode child : children(node)) {
            collect(child, walk, source, text, function, declarations, addressFacts);
        }
    }

    private static DeclarationFacts.Declaration declaration(
            JsonNode node,
            Walk walk,
            Path source,
            Text text,
            String function,
            DeclarationFacts.Kind kind,
            AddressFacts addressFacts) {
        String name = text(node, "name");
        Position declared = walk.position(node.get("loc"), source);
        int nameIndex = text.confirmedIndex(declared, name);
        Position range = walk.position(node.path("range").has("begin")
                ? node.get("range").get("begin") : null, source);
        int startIndex = text.index(range);
        Integer nameLine = nameIndex < 0 ? declared.line() : Integer.valueOf(text.lineOf(nameIndex));
        Integer nameColumn = nameIndex < 0 ? null : Integer.valueOf(text.columnOf(nameIndex));
        Integer startLine = startIndex < 0 ? null : Integer.valueOf(text.lineOf(startIndex));
        Integer startColumn = startIndex < 0 ? null : Integer.valueOf(text.columnOf(startIndex));
        return new DeclarationFacts.Declaration(
                function,
                kind,
                name,
                node.path("type").path("qualType").asText(""),
                kind == PARAMETER ? AUTOMATIC : storage(node),
                node.hasNonNull("init"),
                addressFacts.taken(node),
                nameLine, nameColumn, startLine, startColumn);
    }

    private static DeclarationFacts.Storage storage(JsonNode node) {
        if (node.hasNonNull("tls")) return UNSUPPORTED;
        String storage = node.path("storageClass").asText("");
        return switch (storage) {
            case "", "auto", "register" -> AUTOMATIC;
            case "static" -> STATIC;
            case "extern" -> EXTERN;
            default -> UNSUPPORTED;
        };
    }

    private record Position(String file, Integer line, Integer column, Integer offset) {

        private static final Position NONE = new Position(null, null, null, null);
    }

    private static final class Walk {
        private final Map<JsonNode, Position> positions = new IdentityHashMap<>();
        private String file;
        private int line;

        private void visit(JsonNode node) {
            if (node.isObject()) {
                if (node.has("offset") || node.has("col") || node.has("line")) {
                    if (node.hasNonNull("file")) file = node.get("file").asText();
                    if (node.hasNonNull("line")) line = node.get("line").asInt();
                    positions.put(node, new Position(file, line,
                            node.hasNonNull("col") ? node.get("col").asInt() : null,
                            node.hasNonNull("offset") ? node.get("offset").asInt() : null));
                }
                node.fields().forEachRemaining(field -> visit(field.getValue()));
            } else if (node.isArray()) {
                node.forEach(this::visit);
            }
        }

        private Position position(JsonNode location, Path source) {
            Position recorded = location == null ? null : positions.get(location);
            if (recorded == null || recorded.file() == null || recorded.line() < 1
                    || !sameFile(recorded.file(), source)) {
                return Position.NONE;
            }
            return recorded;
        }

        private static boolean sameFile(String file, Path source) {
            try {
                return Path.of(file).toAbsolutePath().normalize().equals(source);
            } catch (RuntimeException error) {
                return false;
            }
        }
    }

    /** The source bytes; Clang columns count bytes, so columns are converted to code points. */
    private record Text(byte[] bytes, int[] lineStarts) {

        private Text(byte[] bytes) {
            this(bytes, lineStarts(bytes));
        }

        private static int[] lineStarts(byte[] bytes) {
            var starts = new ArrayList<Integer>();
            starts.add(0);
            for (int index = 0; index < bytes.length; index++) {
                if (bytes[index] == '\n' && index + 1 < bytes.length) starts.add(index + 1);
            }
            return starts.stream().mapToInt(Integer::intValue).toArray();
        }

        private int index(Position position) {
            if (position == null || position == Position.NONE || position.line() == null
                    || position.line() < 1 || position.line() > lineStarts.length) return -1;
            int lineEnd = position.line() < lineStarts.length
                    ? lineStarts[position.line()] : bytes.length;
            if (position.column() != null) {
                int index = lineStarts[position.line() - 1] + position.column() - 1;
                if (index >= lineStarts[position.line() - 1] && index < lineEnd) return index;
            }
            if (position.offset() != null && position.offset() >= lineStarts[position.line() - 1]
                    && position.offset() < lineEnd) return position.offset();
            return -1;
        }

        private int confirmedIndex(Position position, String name) {
            if (position == Position.NONE || name.isEmpty()) return -1;
            byte[] expected = name.getBytes(StandardCharsets.UTF_8);
            if (position.offset() != null) {
                for (int candidate : new int[] {position.offset(), position.offset() - 1}) {
                    if (candidate >= 0 && startsWith(candidate, expected)
                            && position.line().equals(lineOf(candidate))) return candidate;
                }
            }
            int fromColumn = index(position);
            return fromColumn >= 0 && startsWith(fromColumn, expected) ? fromColumn : -1;
        }

        private boolean startsWith(int index, byte[] expected) {
            return index >= 0 && index + expected.length <= bytes.length
                    && java.util.Arrays.equals(bytes, index, index + expected.length,
                            expected, 0, expected.length);
        }

        private int lineOf(int index) {
            for (int line = lineStarts.length; line >= 1; line--) {
                if (index >= lineStarts[line - 1]) return line;
            }
            return -1;
        }

        private int columnOf(int index) {
            int line = lineOf(index);
            String prefix = new String(bytes, lineStarts[line - 1],
                    index - lineStarts[line - 1], StandardCharsets.UTF_8);
            return prefix.codePointCount(0, prefix.length()) + 1;
        }
    }

    private static List<JsonNode> children(JsonNode node) {
        var children = new ArrayList<JsonNode>();
        if (node.path("inner").isArray()) node.get("inner").forEach(children::add);
        return children;
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    private static Duration elapsed(long startedNanos) {
        return Duration.ofNanos(System.nanoTime() - startedNanos);
    }

    private static String compact(String diagnostic) {
        String value = diagnostic == null ? "" : diagnostic.strip().replaceAll("\\s+", " ");
        if (value.length() <= MAX_DIAGNOSTIC_LENGTH) return value;
        return value.substring(0, MAX_DIAGNOSTIC_LENGTH) + "...";
    }
}
