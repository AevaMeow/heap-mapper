package heapmapper.frontend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static heapmapper.frontend.Cxx17EligibilityValidator.Reason;

/** Uses Clang's structured JSON AST to enforce the bounded C++17 source contract. */
public final class ClangCxx17EligibilityValidator implements Cxx17EligibilityValidator {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern RAW_POINTER = Pattern.compile(
            "^(?:struct\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s+\\*$");
    private static final long DEFAULT_MAX_OUTPUT_BYTES = 128L * 1024 * 1024;
    private static final int MAX_DIAGNOSTIC_LENGTH = 4_000;

    private final String compiler;
    private final Duration timeout;
    private final long maxOutputBytes;

    public ClangCxx17EligibilityValidator() {
        this("clang", Duration.ofSeconds(30), DEFAULT_MAX_OUTPUT_BYTES);
    }

    public ClangCxx17EligibilityValidator(
            String compiler, Duration timeout, long maxOutputBytes) {
        this.compiler = requireText(compiler, "Clang executable");
        this.timeout = Objects.requireNonNull(timeout, "Clang eligibility timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Clang eligibility timeout must be positive");
        }
        if (maxOutputBytes < 1024) {
            throw new IllegalArgumentException(
                    "Clang eligibility output limit must be at least 1024 bytes");
        }
        this.maxOutputBytes = maxOutputBytes;
    }

    @Override
    public TranslationUnit validate(Path requestedSource) throws IOException {
        Path source = Objects.requireNonNull(requestedSource, "C++17 source")
                .toAbsolutePath().normalize();
        if (!Files.isRegularFile(source)) {
            throw new IOException("C++17 source file does not exist: " + source);
        }

        Path workspace = Files.createTempDirectory("heap-mapper-cxx-eligibility-");
        Path stdout = workspace.resolve("clang-ast.json");
        Path stderr = workspace.resolve("clang-ast.log");
        try {
            ProcessResult process = runClang(source, stdout, stderr);
            if (process.exitCode() != 0) {
                if (process.exitCode() != 1) {
                    throw new IOException(
                            "Clang C++17 eligibility check failed with exit code "
                                    + process.exitCode() + ": " + compact(process.stderr()));
                }
                String diagnostic = process.stderr().isBlank()
                        ? "Clang rejected the C++17 translation unit"
                        : process.stderr();
                var unsupported = new Unsupported(
                        Reason.INVALID_CXX17_SOURCE, compact(diagnostic));
                return function -> unsupported;
            }
            JsonNode root = parseRoot(stdout);
            if (!"TranslationUnitDecl".equals(text(root, "kind"))) {
                throw new IOException("Clang C++17 AST root is not a TranslationUnitDecl");
            }
            return new ParsedTranslationUnit(source, Files.size(source), root)::target;
        } finally {
            deleteRecursively(workspace);
        }
    }

    private ProcessResult runClang(Path source, Path stdout, Path stderr) throws IOException {
        var command = new ArrayList<String>();
        command.add(compiler);
        command.add("--driver-mode=g++");
        command.add("-std=c++17");
        command.add("-fsyntax-only");
        command.add("-Xclang");
        command.add("-ast-dump=json");
        if (source.getParent() != null) {
            command.add("-iquote");
            command.add(source.getParent().toString());
        }
        command.add(source.toString());

        Process process;
        try {
            long fileBlocks = Math.max(2, (maxOutputBytes + 511) / 512);
            var limitedCommand = new ArrayList<String>();
            limitedCommand.add("/bin/sh");
            limitedCommand.add("-c");
            limitedCommand.add("ulimit -f \"$1\"; shift; exec \"$@\"");
            limitedCommand.add("heap-mapper-cxx-eligibility");
            limitedCommand.add(Long.toString(fileBlocks));
            limitedCommand.addAll(command);
            process = new ProcessBuilder(limitedCommand)
                    .directory(source.getParent() == null ? null : source.getParent().toFile())
                    .redirectOutput(stdout.toFile())
                    .redirectError(stderr.toFile())
                    .start();
        } catch (IOException error) {
            throw new IOException("failed to start Clang C++17 eligibility check: " + compiler,
                    error);
        }

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            terminate(process);
            Thread.currentThread().interrupt();
            throw new IOException("Clang C++17 eligibility check was interrupted", error);
        }
        if (!finished) {
            terminate(process);
            throw new IOException("Clang C++17 eligibility check timed out after " + timeout);
        }
        long stdoutSize = Files.size(stdout);
        long stderrSize = Files.size(stderr);
        if (stdoutSize >= maxOutputBytes || stderrSize >= maxOutputBytes) {
            throw new IOException(
                    "Clang C++17 eligibility output exceeded " + maxOutputBytes + " bytes");
        }
        return new ProcessResult(
                process.exitValue(), Files.readString(stderr, StandardCharsets.UTF_8));
    }

    private static JsonNode parseRoot(Path ast) throws IOException {
        try (InputStream input = Files.newInputStream(ast)) {
            Iterator<JsonNode> values = JSON.readerFor(JsonNode.class).readValues(input);
            if (!values.hasNext()) throw new IOException("Clang produced an empty C++17 AST");
            JsonNode root = values.next();
            if (values.hasNext()) {
                throw new IOException("Clang produced multiple unfiltered C++17 AST roots");
            }
            return root;
        } catch (IOException error) {
            if (error.getMessage() != null && error.getMessage().startsWith("Clang produced")) {
                throw error;
            }
            throw new IOException("Clang produced invalid C++17 AST JSON: "
                    + error.getMessage(), error);
        }
    }

    private static void terminate(Process process) {
        process.descendants().filter(ProcessHandle::isAlive)
                .forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static String compact(String diagnostic) {
        String value = diagnostic.strip().replaceAll("\\s+", " ");
        if (value.length() <= MAX_DIAGNOSTIC_LENGTH) return value;
        return value.substring(0, MAX_DIAGNOSTIC_LENGTH) + "...";
    }

    private static String requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.strip();
    }

    private record ProcessResult(int exitCode, String stderr) {}

    private static final class ParsedTranslationUnit {
        private final Path source;
        private final long sourceSize;
        private final JsonNode root;
        private final Map<String, Result> results = new HashMap<>();

        private ParsedTranslationUnit(Path source, long sourceSize, JsonNode root) {
            this.source = source;
            this.sourceSize = sourceSize;
            this.root = root;
        }

        private Result target(String requestedFunction) {
            String function = requireText(requestedFunction, "C++17 target function");
            return results.computeIfAbsent(function, this::classifyTarget);
        }

        private Result classifyTarget(String function) {
            List<JsonNode> topLevel = children(root);
            if (containsNamed(topLevel, "FunctionTemplateDecl", function)) {
                return unsupported(Reason.FUNCTION_TEMPLATE_UNSUPPORTED,
                        "target function '" + function + "' is a function template");
            }
            if (nestedNamed(topLevel, "NamespaceDecl", "FunctionDecl", function)) {
                return unsupported(Reason.NAMESPACE_TARGET_UNSUPPORTED,
                        "target function '" + function + "' is declared in a namespace");
            }
            if (nestedNamed(topLevel, "CXXRecordDecl", "CXXMethodDecl", function)) {
                return unsupported(Reason.MEMBER_FUNCTION_UNSUPPORTED,
                        "target function '" + function + "' is a member function");
            }

            List<JsonNode> declarations = topLevel.stream()
                    .filter(node -> "FunctionDecl".equals(text(node, "kind")))
                    .filter(node -> function.equals(text(node, "name")))
                    .filter(this::isSourceLocal)
                    .toList();
            if (declarations.isEmpty()) {
                return unsupported(Reason.TARGET_FUNCTION_NOT_FOUND,
                        "global target function '" + function + "' was not found in " + source);
            }
            Set<String> signatures = new LinkedHashSet<>();
            declarations.forEach(node -> signatures.add(qualifiedType(node)));
            List<JsonNode> definitions = declarations.stream()
                    .filter(ParsedTranslationUnit::hasBody)
                    .toList();
            if (signatures.size() != 1 || definitions.size() > 1) {
                return unsupported(Reason.AMBIGUOUS_TARGET_FUNCTION,
                        "target function '" + function + "' is overloaded or ambiguous");
            }
            if (definitions.isEmpty()) {
                return unsupported(Reason.TARGET_FUNCTION_NOT_FOUND,
                        "target function '" + function + "' has no source definition");
            }

            JsonNode definition = definitions.getFirst();
            if (definition.path("variadic").asBoolean(false)) {
                return unsupported(Reason.TARGET_SIGNATURE_UNSUPPORTED,
                        "target function '" + function + "' must not be variadic");
            }
            if (!qualifiedType(definition).startsWith("void (")) {
                return unsupported(Reason.TARGET_SIGNATURE_UNSUPPORTED,
                        "target function '" + function + "' must return void");
            }
            List<JsonNode> parameters = children(definition).stream()
                    .filter(node -> "ParmVarDecl".equals(text(node, "kind")))
                    .toList();
            if (parameters.size() != 1) {
                return unsupported(Reason.TARGET_SIGNATURE_UNSUPPORTED,
                        "target function '" + function
                                + "' must have exactly one parameter");
            }
            String parameterType = qualifiedType(parameters.getFirst());
            if (isReference(parameterType)) {
                return unsupported(Reason.REFERENCE_UNSUPPORTED,
                        "target parameter type '" + parameterType + "' is a reference");
            }
            if (isSmartPointer(parameterType)) {
                return unsupported(Reason.SMART_POINTER_UNSUPPORTED,
                        "target parameter type '" + parameterType + "' is a smart pointer");
            }
            Matcher pointer = RAW_POINTER.matcher(parameterType);
            if (!pointer.matches()) {
                return unsupported(Reason.TARGET_SIGNATURE_UNSUPPORTED,
                        "target parameter type '" + parameterType
                                + "' is not a raw depth-1 pointer");
            }
            String recordName = pointer.group(1);
            Result recordResult = validateRecord(topLevel, recordName);
            if (!(recordResult instanceof Eligible)) return recordResult;

            JsonNode body = children(definition).stream()
                    .filter(node -> "CompoundStmt".equals(text(node, "kind")))
                    .findFirst().orElseThrow();
            return validateBody(body, recordName);
        }

        private Result validateRecord(List<JsonNode> topLevel, String recordName) {
            if (containsNamed(topLevel, "ClassTemplateDecl", recordName)) {
                return unsupported(Reason.FIELD_TYPE_UNSUPPORTED,
                        "root type '" + recordName + "' is a class template");
            }
            List<JsonNode> records = topLevel.stream()
                    .filter(node -> "CXXRecordDecl".equals(text(node, "kind")))
                    .filter(node -> !node.path("isImplicit").asBoolean(false))
                    .filter(node -> node.path("completeDefinition").asBoolean(false))
                    .filter(node -> recordName.equals(text(node, "name")))
                    .filter(this::isSourceLocal)
                    .toList();
            if (records.isEmpty()) {
                return unsupported(Reason.ROOT_RECORD_NOT_FOUND,
                        "complete root record '" + recordName + "' was not found in " + source);
            }
            if (records.size() != 1) {
                return unsupported(Reason.AMBIGUOUS_ROOT_RECORD,
                        "root record '" + recordName + "' has multiple complete definitions");
            }
            JsonNode record = records.getFirst();
            if (!"struct".equals(text(record, "tagUsed"))) {
                return unsupported(Reason.CLASS_UNSUPPORTED,
                        "root record '" + recordName + "' must be declared as struct");
            }
            JsonNode bases = record.path("bases");
            if (bases.isArray() && !bases.isEmpty()) {
                return unsupported(Reason.INHERITANCE_UNSUPPORTED,
                        "root struct '" + recordName + "' must not have base classes");
            }

            List<JsonNode> members = children(record);
            for (JsonNode member : members) {
                String kind = text(member, "kind");
                if (member.path("isImplicit").asBoolean(false)) continue;
                if ("CXXConstructorDecl".equals(kind)) {
                    return unsupported(Reason.USER_CONSTRUCTOR_UNSUPPORTED,
                            "root struct '" + recordName
                                    + "' has a user-declared constructor");
                }
                if ("CXXDestructorDecl".equals(kind)) {
                    return unsupported(Reason.USER_DESTRUCTOR_UNSUPPORTED,
                            "root struct '" + recordName
                                    + "' has a user-declared destructor");
                }
                if (Set.of(
                        "CXXMethodDecl",
                        "CXXConversionDecl",
                        "FunctionTemplateDecl").contains(kind)) {
                    Reason reason = member.path("virtual").asBoolean(false)
                            ? Reason.VIRTUAL_METHOD_UNSUPPORTED
                            : Reason.RECORD_METHOD_UNSUPPORTED;
                    return unsupported(reason,
                            "root struct '" + recordName + "' has method '"
                                    + text(member, "name") + "'");
                }
            }

            String access = "public";
            boolean selfPointer = false;
            for (JsonNode member : members) {
                String kind = text(member, "kind");
                if ("AccessSpecDecl".equals(kind)) {
                    access = text(member, "access");
                    continue;
                }
                if ("VarDecl".equals(kind) && !member.path("isImplicit").asBoolean(false)) {
                    return unsupported(Reason.STATIC_FIELD_UNSUPPORTED,
                            "root struct '" + recordName + "' has static data member '"
                                    + text(member, "name") + "'");
                }
                if (!"FieldDecl".equals(kind)) continue;
                String field = text(member, "name");
                if (!"public".equals(access)) {
                    return unsupported(Reason.NON_PUBLIC_FIELD_UNSUPPORTED,
                            "field '" + recordName + "." + field + "' is " + access);
                }
                if (member.path("hasInClassInitializer").asBoolean(false)) {
                    return unsupported(Reason.DEFAULT_MEMBER_INITIALIZER_UNSUPPORTED,
                            "field '" + recordName + "." + field
                                    + "' has a default member initializer");
                }
                if (member.path("isBitfield").asBoolean(false)) {
                    return unsupported(Reason.BIT_FIELD_UNSUPPORTED,
                            "field '" + recordName + "." + field + "' is a bit-field");
                }
                String type = qualifiedType(member);
                if (isReference(type)) {
                    return unsupported(Reason.REFERENCE_UNSUPPORTED,
                            "field '" + recordName + "." + field
                                    + "' has reference type '" + type + "'");
                }
                if (isSmartPointer(type)) {
                    return unsupported(Reason.SMART_POINTER_UNSUPPORTED,
                            "field '" + recordName + "." + field
                                    + "' has smart-pointer type '" + type + "'");
                }
                if ("int".equals(type)) continue;
                Matcher pointer = RAW_POINTER.matcher(type);
                if (pointer.matches() && recordName.equals(pointer.group(1))) {
                    selfPointer = true;
                    continue;
                }
                return unsupported(Reason.FIELD_TYPE_UNSUPPORTED,
                        "field '" + recordName + "." + field
                                + "' has unsupported type '" + type + "'");
            }
            if (!selfPointer) {
                return unsupported(Reason.SELF_POINTER_FIELD_REQUIRED,
                        "root struct '" + recordName
                                + "' has no raw self-referential pointer field");
            }

            JsonNode data = record.path("definitionData");
            if (!data.path("isAggregate").asBoolean(false)) {
                return unsupported(Reason.NON_AGGREGATE_RECORD_UNSUPPORTED,
                        "root struct '" + recordName + "' is not an aggregate");
            }
            if (!data.path("isTrivial").asBoolean(false)) {
                return unsupported(Reason.NON_TRIVIAL_RECORD_UNSUPPORTED,
                        "root struct '" + recordName + "' is not trivial");
            }
            if (!data.path("dtor").path("trivial").asBoolean(false)) {
                return unsupported(Reason.NON_TRIVIAL_DESTRUCTOR_UNSUPPORTED,
                        "root struct '" + recordName + "' is not trivially destructible");
            }
            if (!data.path("isStandardLayout").asBoolean(false)) {
                return unsupported(Reason.NON_STANDARD_LAYOUT_RECORD_UNSUPPORTED,
                        "root struct '" + recordName + "' is not standard-layout");
            }
            return new Eligible();
        }

        private Result validateBody(JsonNode body, String recordName) {
            var nodes = new ArrayList<JsonNode>();
            collect(body, nodes);
            for (JsonNode node : nodes) {
                String kind = text(node, "kind");
                if ("CXXNewExpr".equals(kind)) {
                    return unsupported(Reason.CXX_NEW_UNSUPPORTED,
                            "target function uses C++ new");
                }
                if ("CXXDeleteExpr".equals(kind)) {
                    return unsupported(Reason.CXX_DELETE_UNSUPPORTED,
                            "target function uses C++ delete");
                }
                if ("CallExpr".equals(kind)
                        && !children(node).isEmpty()
                        && referencesFunction(children(node).getFirst(), "free")) {
                    return unsupported(Reason.C_FREE_UNSUPPORTED,
                            "target function uses C free");
                }
                if (Set.of(
                        "CXXConstructExpr",
                        "CXXTemporaryObjectExpr",
                        "CXXBindTemporaryExpr",
                        "MaterializeTemporaryExpr",
                        "LambdaExpr").contains(kind)) {
                    return unsupported(Reason.CXX_OBJECT_CONSTRUCTION_UNSUPPORTED,
                            "target function contains unsupported C++ object construction '"
                                    + kind + "'");
                }
                if ("VarDecl".equals(kind)) {
                    if ("static".equals(text(node, "storageClass"))) {
                        return unsupported(Reason.STATIC_LOCAL_UNSUPPORTED,
                                "target function declares static local '"
                                        + text(node, "name") + "'; a static local keeps its"
                                        + " value between calls, which is not modelled");
                    }
                    String type = qualifiedType(node);
                    if (isReference(type)) {
                        return unsupported(Reason.REFERENCE_UNSUPPORTED,
                                "target function declares reference local type '" + type + "'");
                    }
                    if (isSmartPointer(type)) {
                        return unsupported(Reason.SMART_POINTER_UNSUPPORTED,
                                "target function declares smart-pointer local type '" + type + "'");
                    }
                    if (!type.isBlank()
                            && !"int".equals(type)
                            && !RAW_POINTER.matcher(type).matches()) {
                        return unsupported(Reason.CXX_OBJECT_CONSTRUCTION_UNSUPPORTED,
                                "target function declares unsupported object local type '"
                                        + type + "'");
                    }
                }
            }
            return new Eligible();
        }

        private static boolean referencesFunction(JsonNode node, String name) {
            JsonNode declaration = node.path("referencedDecl");
            if ("FunctionDecl".equals(text(declaration, "kind"))
                    && name.equals(text(declaration, "name"))) {
                return true;
            }
            return children(node).stream()
                    .anyMatch(child -> referencesFunction(child, name));
        }

        private boolean containsNamed(
                List<JsonNode> nodes, String kind, String name) {
            return nodes.stream().anyMatch(node -> kind.equals(text(node, "kind"))
                    && name.equals(text(node, "name")) && isSourceLocal(node));
        }

        private boolean nestedNamed(
                List<JsonNode> nodes, String ownerKind, String kind, String name) {
            for (JsonNode node : nodes) {
                if (!ownerKind.equals(text(node, "kind")) || !isSourceLocal(node)) continue;
                var descendants = new ArrayList<JsonNode>();
                collect(node, descendants);
                if (descendants.stream().anyMatch(descendant ->
                        kind.equals(text(descendant, "kind"))
                                && name.equals(text(descendant, "name")))) return true;
            }
            return false;
        }

        private boolean isSourceLocal(JsonNode node) {
            JsonNode location = node.path("loc");
            if (location.has("expansionLoc")) location = location.path("expansionLoc");
            if (location.has("includedFrom")) return false;
            String file = text(location, "file");
            if (!file.isBlank()) {
                try {
                    Path path = Path.of(file);
                    if (!path.isAbsolute() && source.getParent() != null) {
                        path = source.getParent().resolve(path);
                    }
                    return path.toAbsolutePath().normalize().equals(source);
                } catch (RuntimeException error) {
                    return false;
                }
            }
            long offset = location.path("offset").asLong(-1);
            return offset >= 0 && offset < sourceSize;
        }

        private static boolean hasBody(JsonNode function) {
            return children(function).stream()
                    .anyMatch(node -> "CompoundStmt".equals(text(node, "kind")));
        }

        private static void collect(JsonNode node, List<JsonNode> result) {
            result.add(node);
            for (JsonNode child : children(node)) collect(child, result);
        }

        private static boolean isReference(String type) {
            return type.contains("&");
        }

        private static boolean isSmartPointer(String type) {
            return type.contains("std::unique_ptr<")
                    || type.contains("std::shared_ptr<")
                    || type.contains("std::weak_ptr<");
        }

        private static Result unsupported(Reason reason, String diagnostic) {
            return new Unsupported(reason, diagnostic);
        }
    }

    private static List<JsonNode> children(JsonNode node) {
        JsonNode inner = node.path("inner");
        if (!inner.isArray()) return List.of();
        var children = new ArrayList<JsonNode>();
        inner.forEach(children::add);
        return children;
    }

    private static String qualifiedType(JsonNode node) {
        return node.path("type").path("qualType").asText("").strip();
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }
}
