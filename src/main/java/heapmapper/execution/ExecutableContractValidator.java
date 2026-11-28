package heapmapper.execution;

import heapmapper.cpg.CpgExpression;
import heapmapper.cpg.CpgMethod;
import heapmapper.cpg.CpgNode;
import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.CpgTypeDecl;
import heapmapper.extractor.CpgStructureExtractor;
import heapmapper.extractor.OperationPhase;
import heapmapper.extractor.OperationProvenance;
import heapmapper.generator.GeneratedTestData;
import heapmapper.generator.GeneratedTestDataValidator;
import heapmapper.model.ResultStatus;
import heapmapper.model.ViolationKind;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ExecutableContractValidator {

    ValidatedContract validate(ExecutableTestRequest request) {
        Path source = request.source();
        CpgSlice slice = request.slice();
        GeneratedTestData data = request.testData();
        if (!Files.isRegularFile(source)) {
            throw unsupported("source file does not exist: " + source);
        }
        if (!sameFile(source, slice.target().point().location().file())
                || !sameFile(source, slice.method().location().file())) {
            throw unsupported("source path does not match the CPG target and method files");
        }

        CpgMethod method = slice.method();
        if (method.parameters().size() != 1) {
            throw unsupported("target method must declare exactly one parameter");
        }
        CpgMethod.Parameter parameter = method.parameters().getFirst();
        if (parameter.index() != 0) {
            throw unsupported("the sole target parameter must have index 0");
        }
        if (parameter.pointerDepth() != 1) {
            throw unsupported("the target parameter must have pointer depth 1");
        }
        if (!"builtin:void".equals(method.returnTypeId())) {
            throw unsupported("target method must return builtin:void");
        }
        if (!method.name().equals(data.targetFunction())
                || !method.name().equals(slice.target().point().function())) {
            throw unsupported("generated and CPG target function identities differ");
        }
        if (!parameter.name().equals(data.rootVariable())) {
            throw unsupported("generated root does not match the CPG parameter identity");
        }

        Map<String, CpgTypeDecl> types = new LinkedHashMap<>();
        slice.types().forEach(type -> types.put(type.id(), type));
        CpgTypeDecl rootType = types.get(parameter.typeId());
        if (rootType == null) {
            throw unsupported("root parameter type is absent from the CPG slice");
        }
        try {
            if (!new CpgStructureExtractor().extract(slice).equals(data.structure())) {
                throw unsupported("generated structure differs from the CPG root type");
            }
            new GeneratedTestDataValidator().validateStructure(data);
        } catch (UnsupportedExecutionException error) {
            throw error;
        } catch (RuntimeException error) {
            throw unsupported("invalid generated input contract: " + error.getMessage());
        }

        Map<String, CpgNode.Symbol> symbols = collectSymbols(slice);
        List<CpgNode.Symbol> rootSymbols = symbols.values().stream()
                .filter(symbol -> symbol.declarationId().equals(parameter.id()))
                .toList();
        if (rootSymbols.size() != 1) {
            throw unsupported("the CPG must identify exactly one root parameter symbol");
        }
        CpgNode.Symbol rootSymbol = rootSymbols.getFirst();
        if (!rootSymbol.name().equals(parameter.name())
                || !rootSymbol.typeId().equals(parameter.typeId())
                || rootSymbol.pointerDepth() != 1) {
            throw unsupported("root symbol metadata differs from its parameter declaration");
        }

        CpgNode target = slice.nodes().stream()
                .filter(node -> node.id().equals(slice.target().nodeId()))
                .findFirst()
                .orElseThrow(() -> unsupported("CPG target node is absent"));
        TargetOperation targetOperation = validateTarget(
                target, symbols, types, parameter);

        List<OperationProvenance> targetOperations = data.metadata().operationProvenance().stream()
                .filter(provenance -> provenance.phase() == OperationPhase.TARGET_OPERATION)
                .toList();
        if (targetOperations.size() != 1) {
            throw unsupported("generated data must retain exactly one target operation");
        }
        OperationProvenance provenance = targetOperations.getFirst();
        if (!provenance.location().equals(slice.target().point().location())
                || !provenance.function().equals(method.name())
                || !provenance.cpgNodeIds().equals(List.of(target.id()))) {
            throw unsupported("generated target provenance differs from the CPG target");
        }
        validateReplayMetadata(data, provenance, targetOperation);
        if (slice.target().point().location().column() == null) {
            throw unsupported("executable target requires an exact source column");
        }
        return new ValidatedContract(
                method, parameter, rootType, target, targetOperation);
    }

    private static TargetOperation validateTarget(
            CpgNode target,
            Map<String, CpgNode.Symbol> symbols,
            Map<String, CpgTypeDecl> types,
            CpgMethod.Parameter parameter) {
        if (target.expression() instanceof CpgExpression.FieldRef field
                && target.call() == null) {
            return validateFieldTarget(target, field, symbols, types, parameter);
        }
        if (target.expression() == null && target.call() != null) {
            return validateFreeTarget(target, symbols, parameter);
        }
        throw unsupported("target must be a structured field read or direct free call");
    }

    private static FieldReadTarget validateFieldTarget(
            CpgNode target,
            CpgExpression.FieldRef field,
            Map<String, CpgNode.Symbol> symbols,
            Map<String, CpgTypeDecl> types,
            CpgMethod.Parameter parameter) {
        if (target.fieldAccesses().size() != 1) {
            throw unsupported("target must contain exactly one field access");
        }
        CpgNode.FieldAccess access = target.fieldAccesses().getFirst();
        if (access.access() != CpgNode.AccessKind.READ
                || !access.baseSymbolId().equals(field.baseSymbolId())
                || !access.fieldName().equals(field.fieldName())
                || !access.ownerTypeId().equals(field.ownerTypeId())
                || !access.resultTypeId().equals(field.resultTypeId())) {
            throw unsupported("target field-read metadata is inconsistent");
        }
        CpgNode.Symbol base = symbols.get(field.baseSymbolId());
        if (base == null || base.pointerDepth() != 1) {
            throw unsupported("target field base must be an identified depth-1 pointer");
        }
        if (!base.typeId().equals(field.ownerTypeId())) {
            throw unsupported("target base and field owner type identities differ");
        }
        if (!parameter.typeId().equals(field.ownerTypeId())) {
            throw unsupported("target field does not belong to the root structure type");
        }
        CpgTypeDecl owner = types.get(field.ownerTypeId());
        CpgTypeDecl.Field declaredField = owner == null ? null : owner.fields().stream()
                .filter(candidate -> candidate.name().equals(field.fieldName()))
                .findFirst()
                .orElse(null);
        if (declaredField == null || !declaredField.typeId().equals(field.resultTypeId())) {
            throw unsupported("target field result type differs from its declaration");
        }
        if (target.typeId() != null && !target.typeId().equals(field.resultTypeId())) {
            throw unsupported("target expression type differs from the field type");
        }
        if (target.uses().size() != 1 || !target.uses().getFirst().id().equals(base.id())) {
            throw unsupported("target field read must use exactly its structured base symbol");
        }
        return new FieldReadTarget(field, base);
    }

    private static FreeTarget validateFreeTarget(
            CpgNode target,
            Map<String, CpgNode.Symbol> symbols,
            CpgMethod.Parameter parameter) {
        CpgNode.Call call = target.call();
        if (call.kind() != CpgNode.CallKind.FREE
                || !"free".equals(call.name())
                || !"free".equals(call.fullName())
                || call.argumentSymbolIds().size() != 1) {
            throw unsupported("target call must be direct standard free with one argument");
        }
        if (!target.definitions().isEmpty() || !target.fieldAccesses().isEmpty()) {
            throw unsupported("target free must not define symbols or access fields");
        }
        String argumentId = call.argumentSymbolIds().getFirst();
        CpgNode.Symbol argument = symbols.get(argumentId);
        if (argument == null
                || argument.pointerDepth() != 1
                || !argument.typeId().equals(parameter.typeId())) {
            throw unsupported("target free argument must be a root-structure pointer symbol");
        }
        if (target.uses().size() != 1 || !target.uses().getFirst().id().equals(argumentId)) {
            throw unsupported("target free must use exactly its structured argument symbol");
        }
        if (target.typeId() != null
                && !"builtin:void".equals(target.typeId())
                && !"unresolved:ANY".equals(target.typeId())) {
            throw unsupported("target free result type must be builtin:void");
        }
        return new FreeTarget(argument);
    }

    private static void validateReplayMetadata(
            GeneratedTestData data,
            OperationProvenance target,
            TargetOperation targetOperation) {
        var metadata = data.metadata();
        if (metadata.replayStatus() == ResultStatus.SAFE) {
            if (metadata.replayViolationKind() != null
                    || metadata.terminalOperationIndex() != null) {
                throw unsupported("SAFE replay metadata contains a terminal violation");
            }
            return;
        }
        boolean compatibleViolation = switch (targetOperation) {
            case FieldReadTarget ignored ->
                    metadata.replayViolationKind() != ViolationKind.DOUBLE_FREE;
            case FreeTarget ignored ->
                    metadata.replayViolationKind() == ViolationKind.DOUBLE_FREE;
        };
        if (metadata.replayStatus() != ResultStatus.VIOLATION
                || metadata.replayViolationKind() == null
                || !compatibleViolation
                || !Integer.valueOf(target.operationIndex())
                        .equals(metadata.terminalOperationIndex())) {
            throw unsupported(
                    "violation replay metadata is incompatible with the selected target");
        }
    }

    private static Map<String, CpgNode.Symbol> collectSymbols(CpgSlice slice) {
        var symbols = new LinkedHashMap<String, CpgNode.Symbol>();
        for (CpgNode node : slice.nodes()) {
            var nodeSymbols = new ArrayList<CpgNode.Symbol>();
            nodeSymbols.addAll(node.definitions());
            nodeSymbols.addAll(node.uses());
            for (CpgNode.Symbol symbol : nodeSymbols) {
                CpgNode.Symbol previous = symbols.putIfAbsent(symbol.id(), symbol);
                if (previous != null && !previous.equals(symbol)) {
                    throw unsupported("conflicting CPG symbol identity: " + symbol.id());
                }
            }
        }
        return symbols;
    }

    private static boolean sameFile(Path source, String locationFile) {
        try {
            return source.equals(Path.of(locationFile).toAbsolutePath().normalize());
        } catch (InvalidPathException error) {
            return false;
        }
    }

    private static UnsupportedExecutionException unsupported(String message) {
        return new UnsupportedExecutionException(message);
    }

    record ValidatedContract(
            CpgMethod method,
            CpgMethod.Parameter parameter,
            CpgTypeDecl rootType,
            CpgNode target,
            TargetOperation targetOperation) {}

    sealed interface TargetOperation permits FieldReadTarget, FreeTarget {}

    record FieldReadTarget(
            CpgExpression.FieldRef field,
            CpgNode.Symbol baseSymbol) implements TargetOperation {}

    record FreeTarget(CpgNode.Symbol argumentSymbol) implements TargetOperation {}
}
