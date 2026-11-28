package heapmapper.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import heapmapper.cpg.SourceLocation;
import heapmapper.execution.ExecutableContractValidator.FieldReadTarget;
import heapmapper.execution.ExecutableContractValidator.FreeTarget;
import heapmapper.execution.ExecutableContractValidator.TargetOperation;
import heapmapper.execution.ExecutableContractValidator.ValidatedContract;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/** Resolves the source statement from Clang's structured AST JSON. */
final class ClangTargetLocator {

    private final ObjectMapper objectMapper = new ObjectMapper();

    LocatedStatement locate(
            String astJson,
            byte[] source,
            ValidatedContract contract,
            SourceLocation targetLocation) {
        List<JsonNode> astNodes = collectAstNodes(parseRoots(astJson));
        List<JsonNode> functionDeclarations = astNodes.stream()
                .filter(node -> "FunctionDecl".equals(text(node, "kind")))
                .toList();
        List<JsonNode> functions = functionDeclarations.stream()
                .filter(node -> contract.method().name().equals(text(node, "name")))
                .filter(ClangTargetLocator::hasBody)
                .toList();
        if (functions.size() != 1) {
            throw unsupported("Clang AST must contain exactly one target function definition");
        }
        JsonNode function = functions.getFirst();
        validateFunction(function, contract);

        var candidates = new ArrayList<Candidate>();
        collectCandidates(
                function,
                new ArrayList<>(),
                source,
                targetLocation,
                contract.targetOperation(),
                candidates);
        if (candidates.size() != 1) {
            String expected = contract.targetOperation() instanceof FieldReadTarget
                    ? "MemberExpr" : "free CallExpr";
            throw unsupported(
                    "source position does not identify exactly one matching " + expected);
        }
        Candidate candidate = candidates.getFirst();
        if (contract.targetOperation() instanceof FreeTarget) {
            validateExternalFree(candidate.node(), functionDeclarations);
        }
        JsonNode statement = directCompoundChild(candidate.ancestors(), candidate.node());
        if (!isExpression(statement)) {
            throw unsupported("target is not inside an unambiguous expression statement");
        }
        switch (contract.targetOperation()) {
            case FieldReadTarget ignored -> {
                requireUnambiguousEvaluation(statement, candidate.node());
                if (!hasReadConversion(candidate.ancestors(), statement)) {
                    throw unsupported("target MemberExpr is not an AST-confirmed field read");
                }
            }
            case FreeTarget ignored -> {
                if (statement != candidate.node()) {
                    throw unsupported("target free must be a standalone expression statement");
                }
            }
        }

        int begin = offset(statement, "begin");
        int end = offset(statement, "end");
        int tokenLength = tokenLength(statement, "end");
        Position beginPosition = position(source, begin);
        Position endPosition = position(source, end);
        if (beginPosition.line() != endPosition.line()) {
            throw unsupported("only single-line expression statements are supported");
        }
        requireStatementTerminator(source, end + tokenLength);
        return new LocatedStatement(
                begin,
                beginPosition.line(),
                pointeeType(function, contract));
    }

    private static void validateExternalFree(
            JsonNode call,
            List<JsonNode> functionDeclarations) {
        JsonNode callee = unwrap(children(call).getFirst());
        String declarationId = callee == null
                ? ""
                : text(callee.path("referencedDecl"), "id");
        if (declarationId.isEmpty()) {
            throw unsupported("target free declaration linkage is unavailable");
        }

        List<JsonNode> freeDeclarations = functionDeclarations.stream()
                .filter(node -> "free".equals(text(node, "name")))
                .toList();
        if (freeDeclarations.stream().noneMatch(
                declaration -> declarationId.equals(text(declaration, "id")))) {
            throw unsupported("target free declaration linkage is unresolved");
        }

        List<JsonNode> declarationFamily = declarationFamily(declarationId, freeDeclarations);
        if (declarationFamily.stream().anyMatch(ClangTargetLocator::hasBody)) {
            throw unsupported("target free resolves to a user-defined function");
        }
        JsonNode referenced = declarationFamily.stream()
                .filter(declaration -> declarationId.equals(text(declaration, "id")))
                .findFirst()
                .orElseThrow(() -> unsupported("target free declaration linkage is unresolved"));
        if (!referenced.path("type").path("qualType").asText().startsWith("void (void *)")
                || declarationFamily.stream().noneMatch(
                        declaration -> "extern".equals(text(declaration, "storageClass")))) {
            throw unsupported("target free declaration is not an external void deallocator");
        }
        if (declarationFamily.stream().noneMatch(
                ClangTargetLocator::hasStandardLibraryProvenance)) {
            throw unsupported("target free declaration has unknown library provenance");
        }
    }

    private static List<JsonNode> declarationFamily(
            String referencedId,
            List<JsonNode> declarations) {
        Set<String> ids = new HashSet<>();
        ids.add(referencedId);
        boolean changed;
        do {
            changed = false;
            for (JsonNode declaration : declarations) {
                String id = text(declaration, "id");
                String previous = text(declaration, "previousDecl");
                if (ids.contains(id) || (!previous.isEmpty() && ids.contains(previous))) {
                    changed |= ids.add(id);
                    if (!previous.isEmpty()) changed |= ids.add(previous);
                }
            }
        } while (changed);
        return declarations.stream()
                .filter(declaration -> ids.contains(text(declaration, "id")))
                .toList();
    }

    private static boolean hasStandardLibraryProvenance(JsonNode declaration) {
        return containsStandardHeader(declaration.path("loc"))
                || containsStandardHeader(declaration.path("range"));
    }

    private static boolean containsStandardHeader(JsonNode node) {
        if (node.isObject()) {
            String file = node.path("file").asText("").replace('\\', '/');
            if (file.startsWith("/")
                    && (file.endsWith("/stdlib.h")
                            || file.endsWith("/cstdlib")
                            || file.endsWith("/malloc.h"))) {
                return true;
            }
            Iterator<JsonNode> values = node.elements();
            while (values.hasNext()) {
                if (containsStandardHeader(values.next())) return true;
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                if (containsStandardHeader(element)) return true;
            }
        }
        return false;
    }

    private static List<JsonNode> collectAstNodes(List<JsonNode> roots) {
        var nodes = new ArrayList<JsonNode>();
        for (JsonNode root : roots) collectAstNodes(root, nodes);
        return nodes;
    }

    private static void collectAstNodes(JsonNode node, List<JsonNode> nodes) {
        nodes.add(node);
        for (JsonNode child : children(node)) collectAstNodes(child, nodes);
    }

    private List<JsonNode> parseRoots(String astJson) {
        try {
            var roots = new ArrayList<JsonNode>();
            Iterator<JsonNode> values = objectMapper.readerFor(JsonNode.class)
                    .readValues(astJson);
            values.forEachRemaining(roots::add);
            return roots;
        } catch (IOException error) {
            throw unsupported("Clang produced invalid AST JSON: " + error.getMessage());
        }
    }

    private static void validateFunction(JsonNode function, ValidatedContract contract) {
        List<JsonNode> parameters = children(function).stream()
                .filter(node -> "ParmVarDecl".equals(text(node, "kind")))
                .toList();
        if (parameters.size() != 1
                || !contract.parameter().name().equals(text(parameters.getFirst(), "name"))) {
            throw unsupported("Clang function parameters differ from the CPG contract");
        }
        String qualifiedType = function.path("type").path("qualType").asText();
        if (!qualifiedType.startsWith("void (")) {
            throw unsupported("Clang function return type differs from the void CPG contract");
        }
    }

    private static String pointeeType(JsonNode function, ValidatedContract contract) {
        JsonNode parameter = children(function).stream()
                .filter(node -> "ParmVarDecl".equals(text(node, "kind")))
                .findFirst()
                .orElseThrow(() -> unsupported("Clang target parameter is absent"));
        String type = parameter.path("type").path("qualType").asText().strip();
        if (!type.endsWith(" *")) {
            throw unsupported("Clang target parameter is not a plain depth-1 pointer");
        }
        String pointee = type.substring(0, type.length() - 2).strip();
        String expected = contract.rootType().name();
        if (!pointee.equals(expected) && !pointee.equals("struct " + expected)) {
            throw unsupported("Clang parameter type differs from the CPG root type");
        }
        return pointee;
    }

    private static void collectCandidates(
            JsonNode node,
            List<JsonNode> ancestors,
            byte[] source,
            SourceLocation target,
            TargetOperation targetOperation,
            List<Candidate> candidates) {
        if (matchesTarget(node, source, target, targetOperation)) {
            candidates.add(new Candidate(node, List.copyOf(ancestors)));
        }
        ancestors.add(node);
        for (JsonNode child : children(node)) {
            collectCandidates(child, ancestors, source, target, targetOperation, candidates);
        }
        ancestors.removeLast();
    }

    private static boolean matchesTarget(
            JsonNode node,
            byte[] source,
            SourceLocation target,
            TargetOperation targetOperation) {
        return switch (targetOperation) {
            case FieldReadTarget field -> matchesMember(node, source, target, field);
            case FreeTarget free -> matchesFreeCall(node, source, target, free);
        };
    }

    private static boolean matchesMember(
            JsonNode node,
            byte[] source,
            SourceLocation target,
            FieldReadTarget fieldTarget) {
        if (!"MemberExpr".equals(text(node, "kind"))
                || !node.path("isArrow").asBoolean(false)
                || !fieldTarget.field().fieldName().equals(text(node, "name"))) {
            return false;
        }
        int begin;
        try {
            begin = offset(node, "begin");
        } catch (UnsupportedExecutionException error) {
            return false;
        }
        Position position = position(source, begin);
        if (position.line() != target.line() || position.column() != target.column()) {
            return false;
        }
        JsonNode base = children(node).isEmpty() ? null : children(node).getFirst();
        while (base != null && ("ImplicitCastExpr".equals(text(base, "kind"))
                || "ParenExpr".equals(text(base, "kind")))) {
            List<JsonNode> inner = children(base);
            base = inner.size() == 1 ? inner.getFirst() : null;
        }
        return base != null
                && "DeclRefExpr".equals(text(base, "kind"))
                && fieldTarget.baseSymbol().name().equals(
                        base.path("referencedDecl").path("name").asText());
    }

    private static boolean matchesFreeCall(
            JsonNode node,
            byte[] source,
            SourceLocation target,
            FreeTarget freeTarget) {
        if (!"CallExpr".equals(text(node, "kind"))
                || !"void".equals(node.path("type").path("qualType").asText())) {
            return false;
        }
        int begin;
        try {
            begin = offset(node, "begin");
        } catch (UnsupportedExecutionException error) {
            return false;
        }
        Position position = position(source, begin);
        if (position.line() != target.line() || position.column() != target.column()) {
            return false;
        }
        List<JsonNode> operands = children(node);
        if (operands.size() != 2) return false;

        JsonNode callee = unwrap(operands.getFirst());
        if (callee == null
                || !"DeclRefExpr".equals(text(callee, "kind"))
                || !"FunctionDecl".equals(
                        callee.path("referencedDecl").path("kind").asText())
                || !"free".equals(
                        callee.path("referencedDecl").path("name").asText())) {
            return false;
        }

        JsonNode argument = unwrap(operands.getLast());
        if (argument == null || !"DeclRefExpr".equals(text(argument, "kind"))) {
            return false;
        }
        String declarationKind = argument.path("referencedDecl").path("kind").asText();
        return ("ParmVarDecl".equals(declarationKind) || "VarDecl".equals(declarationKind))
                && freeTarget.argumentSymbol().name().equals(
                        argument.path("referencedDecl").path("name").asText());
    }

    private static JsonNode unwrap(JsonNode node) {
        JsonNode current = node;
        while (current != null && isTransparentWrapper(text(current, "kind"))) {
            List<JsonNode> inner = children(current);
            current = inner.size() == 1 ? inner.getFirst() : null;
        }
        return current;
    }

    private static JsonNode directCompoundChild(
            List<JsonNode> ancestors,
            JsonNode target) {
        for (int index = ancestors.size() - 1; index >= 0; index--) {
            if ("CompoundStmt".equals(text(ancestors.get(index), "kind"))) {
                return index + 1 < ancestors.size() ? ancestors.get(index + 1) : target;
            }
        }
        throw unsupported("target is not enclosed by a compound statement");
    }

    private static boolean hasReadConversion(List<JsonNode> ancestors, JsonNode statement) {
        int statementIndex = ancestors.indexOf(statement);
        for (int index = statementIndex + 1; index < ancestors.size(); index++) {
            JsonNode node = ancestors.get(index);
            if ("ImplicitCastExpr".equals(text(node, "kind"))
                    && "LValueToRValue".equals(text(node, "castKind"))) {
                return true;
            }
        }
        return false;
    }

    private static void requireUnambiguousEvaluation(JsonNode statement, JsonNode target) {
        String rootKind = text(statement, "kind");
        if (!rootKind.equals("CallExpr") && !isTransparentWrapper(rootKind)) {
            throw unsupported("target expression statement has unsupported evaluation semantics");
        }
        validateEvaluationNode(statement, target, statement);
    }

    private static void validateEvaluationNode(
            JsonNode node,
            JsonNode target,
            JsonNode statement) {
        String kind = text(node, "kind");
        boolean allowed = node == target
                || kind.equals("DeclRefExpr")
                || kind.equals("StringLiteral")
                || kind.equals("IntegerLiteral")
                || kind.equals("CharacterLiteral")
                || isTransparentWrapper(kind)
                || kind.equals("CallExpr") && node == statement;
        if (!allowed || kind.equals("MemberExpr") && node != target) {
            throw unsupported(
                    "target statement contains another potentially faulting AST operation: "
                            + kind);
        }
        for (JsonNode child : children(node)) {
            validateEvaluationNode(child, target, statement);
        }
    }

    private static boolean isTransparentWrapper(String kind) {
        return kind.equals("ImplicitCastExpr")
                || kind.equals("ParenExpr")
                || kind.equals("CStyleCastExpr")
                || kind.equals("CXXStaticCastExpr");
    }

    private static boolean isExpression(JsonNode node) {
        String kind = text(node, "kind");
        return kind.endsWith("Expr")
                || kind.endsWith("Operator")
                || kind.equals("BinaryConditionalOperator");
    }

    private static void requireStatementTerminator(byte[] source, int afterToken) {
        int index = afterToken;
        while (index < source.length && (source[index] == ' ' || source[index] == '\t')) index++;
        if (index >= source.length || source[index] != ';') {
            throw unsupported("Clang expression range is not followed by an unambiguous semicolon");
        }
    }

    private static boolean hasBody(JsonNode function) {
        return children(function).stream()
                .anyMatch(node -> "CompoundStmt".equals(text(node, "kind")));
    }

    private static int offset(JsonNode node, String endpoint) {
        JsonNode location = node.path("range").path(endpoint);
        if (location.has("expansionLoc")) location = location.path("expansionLoc");
        if (!location.has("offset") || !location.path("offset").canConvertToInt()) {
            throw unsupported("Clang AST node has no concrete source offset");
        }
        return location.path("offset").asInt();
    }

    private static int tokenLength(JsonNode node, String endpoint) {
        JsonNode location = node.path("range").path(endpoint);
        if (location.has("expansionLoc")) location = location.path("expansionLoc");
        return location.path("tokLen").asInt(1);
    }

    private static Position position(byte[] source, int offset) {
        if (offset < 0 || offset >= source.length) {
            throw unsupported("Clang AST offset is outside the source file");
        }
        int line = 1;
        int column = 1;
        for (int index = 0; index < offset; index++) {
            if (source[index] == '\n') {
                line++;
                column = 1;
            } else {
                column++;
            }
        }
        return new Position(line, column);
    }

    private static List<JsonNode> children(JsonNode node) {
        JsonNode inner = node.path("inner");
        if (!inner.isArray()) return List.of();
        var result = new ArrayList<JsonNode>();
        inner.forEach(result::add);
        return result;
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    private static UnsupportedExecutionException unsupported(String message) {
        return new UnsupportedExecutionException(message);
    }

    record LocatedStatement(int insertionOffset, int line, String pointeeType) {}

    private record Candidate(JsonNode node, List<JsonNode> ancestors) {}

    private record Position(int line, int column) {}
}
