package heapmapper.extractor;

import heapmapper.cpg.CpgMethod;
import heapmapper.cpg.CpgSlice;
import heapmapper.cpg.CpgTypeDecl;
import heapmapper.model.FieldModel;
import heapmapper.model.StructureModel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import static heapmapper.extractor.UnsupportedCpgStructureException.Reason;

/** Extracts only the recursive node type; heap shape remains path-dependent. */
public final class CpgStructureExtractor {

    public StructureModel extract(CpgSlice slice) {
        Objects.requireNonNull(slice, "CPG slice");
        requireTargetMethod(slice);

        List<CpgMethod.Parameter> pointerParameters = slice.method().parameters().stream()
                .filter(parameter -> parameter.pointerDepth() > 0)
                .toList();
        if (pointerParameters.isEmpty()) {
            throw unsupported(Reason.NO_ROOT_POINTER, "target method has no pointer parameter");
        }
        CpgMethod.Parameter unsupportedDepth = pointerParameters.stream()
                .filter(parameter -> parameter.pointerDepth() != 1)
                .min(Comparator.comparingInt(CpgMethod.Parameter::index))
                .orElse(null);
        if (unsupportedDepth != null) {
            throw unsupported(
                    Reason.POINTER_DEPTH_GT_ONE,
                    "root parameter '" + unsupportedDepth.name() + "' has pointer depth "
                            + unsupportedDepth.pointerDepth());
        }

        List<String> rootTypeIds = pointerParameters.stream()
                .map(CpgMethod.Parameter::typeId)
                .distinct()
                .sorted()
                .toList();
        if (rootTypeIds.size() > 1) {
            throw unsupported(
                    Reason.MULTIPLE_ROOT_POINTERS,
                    "pointer parameters reference multiple root types: "
                            + String.join(", ", rootTypeIds));
        }
        String rootTypeId = rootTypeIds.getFirst();

        Map<String, List<CpgTypeDecl>> typesById = slice.types().stream()
                .collect(Collectors.groupingBy(CpgTypeDecl::id));
        List<CpgTypeDecl> rootMatches =
                typesById.getOrDefault(rootTypeId, List.of());
        if (rootMatches.isEmpty()) {
            throw unsupported(
                    Reason.UNRESOLVED_TYPE,
                    "root parameter type is not present in the CPG slice: "
                            + rootTypeId);
        }
        if (rootMatches.size() > 1) {
            throw unsupported(
                    Reason.AMBIGUOUS_TYPE_DECL,
                    "multiple type declarations match root parameter type: "
                            + rootTypeId);
        }

        CpgTypeDecl rootType = rootMatches.getFirst();
        if (rootType.kind() == CpgTypeDecl.Kind.UNION) {
            throw unsupported(Reason.UNION_TYPE, "root type is a union: " + rootType.name());
        }
        if (rootType.kind() != CpgTypeDecl.Kind.STRUCT
                && rootType.kind() != CpgTypeDecl.Kind.TYPEDEF) {
            throw unsupported(
                    Reason.UNRESOLVED_TYPE,
                    "root parameter does not resolve to a struct: " + rootType.id());
        }

        Map<String, CpgTypeDecl> uniqueTypes = slice.types().stream()
                .collect(Collectors.toMap(CpgTypeDecl::id, Function.identity()));
        var fields = new ArrayList<FieldModel>();
        boolean recursive = false;
        for (CpgTypeDecl.Field field : rootType.fields()) {
            switch (field.kind()) {
                case INTEGER -> fields.add(FieldModel.intField(field.name()));
                case POINTER -> {
                    if (field.pointerDepth() > 1) {
                        throw unsupported(
                                Reason.POINTER_DEPTH_GT_ONE,
                                "field '" + field.name() + "' has pointer depth "
                                        + field.pointerDepth());
                    }
                    if (rootType.id().equals(field.referencedTypeId())) {
                        fields.add(FieldModel.pointerField(field.name(), rootType.name()));
                        recursive = true;
                    } else {
                        rejectForeignPointer(field, rootType, uniqueTypes);
                    }
                }
                case ARRAY -> throw unsupported(
                        Reason.ARRAY_FIELD,
                        "array field is unsupported: " + rootType.name() + "." + field.name());
                case UNION -> throw unsupported(
                        Reason.UNION_TYPE,
                        "union field is unsupported: " + rootType.name() + "." + field.name());
                case FUNCTION_POINTER -> throw unsupported(
                        Reason.FUNCTION_POINTER_FIELD,
                        "function pointer field is unsupported: "
                                + rootType.name() + "." + field.name());
                case OTHER -> throw unsupported(
                        Reason.UNSUPPORTED_FIELD_TYPE,
                        "unsupported field type: " + rootType.name() + "." + field.name());
            }
        }

        if (!recursive) {
            throw unsupported(
                    Reason.NO_RECURSIVE_POINTER_FIELD,
                    "type " + rootType.name() + " has no self-referential pointer field");
        }
        return new StructureModel(rootType.name(), fields);
    }

    private static void requireTargetMethod(CpgSlice slice) {
        var point = slice.target().point();
        var method = slice.method();
        boolean sameFunction = point.function().equals(method.name());
        boolean sameFile = point.location().file().equals(method.location().file());
        boolean targetInsideMethod = point.location().line() >= method.location().line();
        if (!sameFunction || !sameFile || !targetInsideMethod) {
            throw unsupported(
                    Reason.AMBIGUOUS_TARGET_METHOD,
                    "slice method does not uniquely contain the target point");
        }
    }

    private static void rejectForeignPointer(
            CpgTypeDecl.Field field,
            CpgTypeDecl rootType,
            Map<String, CpgTypeDecl> types) {
        CpgTypeDecl foreignType = types.get(field.referencedTypeId());
        if (foreignType != null) {
            if (foreignType.kind() == CpgTypeDecl.Kind.UNION) {
                throw unsupported(
                        Reason.UNION_TYPE,
                        "field '" + field.name() + "' points to union " + foreignType.name());
            }
            if (reachesType(foreignType, rootType.id(), types, new HashSet<>())) {
                throw unsupported(
                        Reason.HETEROGENEOUS_RECURSION,
                        "field '" + field.name() + "' participates in recursion between "
                                + rootType.name() + " and " + foreignType.name());
            }
        }
        throw unsupported(
                Reason.FOREIGN_STRUCT_POINTER,
                "field '" + field.name() + "' points outside " + rootType.name() + ": "
                + field.referencedTypeId());
    }

    private static boolean reachesType(
            CpgTypeDecl current,
            String targetTypeId,
            Map<String, CpgTypeDecl> types,
            HashSet<String> visited) {
        if (!visited.add(current.id())) return false;
        for (CpgTypeDecl.Field field : current.fields()) {
            if (field.kind() != CpgTypeDecl.FieldKind.POINTER) continue;
            if (targetTypeId.equals(field.referencedTypeId())) return true;
            CpgTypeDecl next = types.get(field.referencedTypeId());
            if (next != null && reachesType(next, targetTypeId, types, visited)) return true;
        }
        return false;
    }

    private static UnsupportedCpgStructureException unsupported(
            Reason reason,
            String message) {
        return new UnsupportedCpgStructureException(reason, message);
    }
}
