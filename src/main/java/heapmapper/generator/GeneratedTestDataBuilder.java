package heapmapper.generator;

import heapmapper.extractor.ExtractedPath;
import heapmapper.extractor.OperationPhase;
import heapmapper.extractor.OperationProvenance;
import heapmapper.model.FieldModel;
import heapmapper.model.MappingResult;
import heapmapper.model.MemoryOrigin;
import heapmapper.model.MemoryObject;
import heapmapper.model.PathOperation;
import heapmapper.model.PointerValue;
import heapmapper.model.ResultStatus;
import heapmapper.model.StructureModel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS;
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT;
import static heapmapper.generator.GeneratedTestDataException.Reason;

/** Projects a supported AddressMapper replay witness to a concrete initial heap. */
public final class GeneratedTestDataBuilder {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern FIELD = Pattern.compile(
            "[A-Za-z_][A-Za-z0-9_]*(?:\\.|->)[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern INTEGER = Pattern.compile("[+-]?\\d+");
    private static final Pattern CONSTRAINT = Pattern.compile(
            "(?<left>.+?)\\s*(?<operator>==|!=)\\s*(?<right>.+?)");

    public GeneratedTestData build(ExtractedPath path, MappingResult mapping) {
        Objects.requireNonNull(path, "extracted path");
        Objects.requireNonNull(mapping, "address mapper result");
        validateContracts(path, mapping);
        validateSupportedPath(path);

        String rootVariable = path.document().entryPointer();
        Integer rootAddress = rootAddress(mapping.variables().get(rootVariable), rootVariable, path);
        InputStructureValidator.validateEntryStructure(mapping, rootAddress);
        validateWitnessObjects(path, mapping);
        if (rootAddress == null) {
            return new GeneratedTestData(
                    rootVariable,
                    path.document().targetFunction(),
                    new GeneratedTestData.NullPointer(BACKEND_WITNESS),
                    mapping.structure(),
                    List.of(),
                    metadata(path, mapping, Map.of()));
        }

        LinkedHashMap<Integer, String> objectIds = discoverObjects(rootAddress, mapping);

        var objects = new ArrayList<GeneratedTestData.HeapObject>(objectIds.size());
        for (Map.Entry<Integer, String> entry : objectIds.entrySet()) {
            objects.add(materializeObject(entry.getKey(), entry.getValue(), objectIds, mapping));
        }
        var addresses = new LinkedHashMap<String, Integer>();
        objectIds.forEach((address, objectId) -> addresses.put(objectId, address));
        return new GeneratedTestData(
                rootVariable,
                path.document().targetFunction(),
                new GeneratedTestData.ObjectReference(
                        objectIds.get(rootAddress), BACKEND_WITNESS),
                mapping.structure(),
                objects,
                metadata(path, mapping, addresses));
    }

    private static void validateContracts(ExtractedPath path, MappingResult mapping) {
        if (!path.document().structure().equals(mapping.structure())
                || !path.document().entryPointer().equals(mapping.rootVariable())
                || !path.document().targetFunction().equals(mapping.targetFunction())) {
            throw failure(Reason.STRUCTURE_MISMATCH,
                    "backend result does not match translated path contract", path, null);
        }
        if (mapping.status() != ResultStatus.SAFE
                && mapping.status() != ResultStatus.VIOLATION) {
            throw failure(Reason.MISSING_CONCRETE_WITNESS,
                    "backend status does not carry a concrete witness: " + mapping.status(),
                    path, null);
        }
        if (mapping.status() == ResultStatus.SAFE
                && (mapping.violationKind() != null
                        || mapping.terminalOperationIndex() != null)) {
            throw failure(Reason.BACKEND_RESULT_MISMATCH,
                    "SAFE backend result carries terminal violation metadata", path, null);
        }
        if (mapping.status() == ResultStatus.VIOLATION) {
            Integer terminal = mapping.terminalOperationIndex();
            if (mapping.violationKind() == null || terminal == null
                    || terminal < 0 || terminal >= path.provenance().size()) {
                throw failure(Reason.BACKEND_RESULT_MISMATCH,
                        "VIOLATION backend result has invalid terminal metadata", path, terminal);
            }
            if (path.provenance().get(terminal).phase() != OperationPhase.TARGET_OPERATION) {
                throw failure(Reason.INCOMPLETE_INITIAL_STATE,
                        "backend replay terminates before the selected target operation",
                        path, terminal);
            }
        }
    }

    public void validateSupportedPath(ExtractedPath path) {
        Objects.requireNonNull(path, "extracted path");
        List<Integer> targets = new ArrayList<>();
        for (int index = 0; index < path.provenance().size(); index++) {
            if (path.provenance().get(index).phase() == OperationPhase.TARGET_OPERATION) {
                targets.add(index);
            }
        }
        int lastIndex = path.document().operations().size() - 1;
        if (!targets.equals(List.of(lastIndex))) {
            throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                    "path must end with exactly one target operation", path,
                    targets.isEmpty() ? null : targets.getFirst());
        }
        PathOperation targetOperation = path.document().operations().get(lastIndex);
        if (!(targetOperation instanceof PathOperation.Deref)
                && !(targetOperation instanceof PathOperation.Free)
                && !(targetOperation instanceof PathOperation.Delete)
                && !(targetOperation instanceof PathOperation.DeleteArray)) {
            throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                    "target operation must be a dereference or a deallocation", path, lastIndex);
        }

        var preflight = new PointerPreflight();
        OperationPhase previous = OperationPhase.INITIAL_STATE_CONSTRAINT;
        for (int index = 0; index < path.document().operations().size(); index++) {
            PathOperation operation = path.document().operations().get(index);
            OperationPhase phase = path.provenance().get(index).phase();
            if (phase.ordinal() < previous.ordinal()) {
                throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                        "operation phases are not ordered initial, runtime, target", path, index);
            }
            previous = phase;
            switch (operation) {
                case PathOperation.Malloc ignored -> throw failure(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "runtime allocation cannot be projected to the initial heap", path, index);
                case PathOperation.Calloc ignored -> throw failure(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "runtime allocation cannot be projected to the initial heap", path, index);
                case PathOperation.New ignored -> throw failure(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "runtime allocation cannot be projected to the initial heap", path, index);
                case PathOperation.NewArray ignored -> throw failure(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "runtime allocation cannot be projected to the initial heap", path, index);
                case PathOperation.Assign(var lhs, var rhs) -> {
                    String normalized = lhs.strip();
                    if (FIELD.matcher(normalized).matches()) {
                        if (phase != OperationPhase.RUNTIME_PATH_OPERATION) {
                            throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                                    "field store is supported only as a runtime operation",
                                    path, index);
                        }
                        preflight.store(normalized, normalize(rhs), path.document().structure());
                    } else {
                        if (!NAME.matcher(normalized).matches()
                                || phase != OperationPhase.RUNTIME_PATH_OPERATION) {
                            throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                                    "unsupported pointer assignment phase or destination",
                                    path, index);
                        }
                        if (normalized.equals(path.document().entryPointer())) {
                            throw failure(Reason.RUNTIME_ROOT_REASSIGNMENT_UNSUPPORTED,
                                    "runtime reassignment of the entry pointer is unsupported",
                                    path, index);
                        }
                        preflight.assign(normalized, normalize(rhs));
                    }
                }
                case PathOperation.Free(var variable) -> {
                    if (phase != OperationPhase.RUNTIME_PATH_OPERATION
                            && phase != OperationPhase.TARGET_OPERATION) {
                        throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                                "free is supported only as a runtime or target operation",
                                path, index);
                    }
                    preflight.markKnown(normalize(variable));
                }
                case PathOperation.Delete(var variable) -> {
                    if (phase != OperationPhase.RUNTIME_PATH_OPERATION
                            && phase != OperationPhase.TARGET_OPERATION) {
                        throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                                "delete is supported only as a runtime or target operation",
                                path, index);
                    }
                    preflight.markKnown(normalize(variable));
                }
                case PathOperation.DeleteArray(var variable) -> {
                    if (phase != OperationPhase.RUNTIME_PATH_OPERATION
                            && phase != OperationPhase.TARGET_OPERATION) {
                        throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                                "delete[] is supported only as a runtime or target operation",
                                path, index);
                    }
                    preflight.markKnown(normalize(variable));
                }
                case PathOperation.Constraint(var expression) -> {
                    if (phase == OperationPhase.TARGET_OPERATION) {
                        throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                                "target operation cannot be a path constraint", path, index);
                    }
                    validateConstraintPreflight(expression, preflight, path, index);
                }
                case PathOperation.Deref(var expression) -> {
                    if (phase == OperationPhase.INITIAL_STATE_CONSTRAINT) {
                        throw failure(Reason.UNSUPPORTED_OPERATION_PHASE,
                                "initial-state operation cannot be a dereference", path, index);
                    }
                    preflight.markFieldBaseKnown(normalize(expression));
                }
                case PathOperation.Declare(var variable, var initial) -> {
                    if (initial instanceof PointerValue.NullPtr) preflight.markKnown(variable);
                }
                case PathOperation.AddrOf(var variable, var origin) -> {
                    if (origin != MemoryOrigin.AUTOMATIC) {
                        throw failure(Reason.LOCAL_OBJECT_UNSUPPORTED,
                                "local object " + variable + " of " + origin
                                        + " storage cannot be projected to the initial heap",
                                path, index);
                    }
                    preflight.markKnown(variable);
                }
                case PathOperation.EnterScope ignored -> { }
                case PathOperation.LeaveScope ignored -> { }
            }
        }
    }

    private static Integer rootAddress(
            PointerValue root,
            String rootVariable,
            ExtractedPath path) {
        if (root == null || root instanceof PointerValue.UnknownPtr) {
            throw failure(Reason.UNRESOLVED_ENTRY_POINTER,
                    "backend witness does not contain entry pointer " + rootVariable,
                    path, null);
        }
        if (root instanceof PointerValue.UninitializedPtr) {
            throw failure(Reason.UNSUPPORTED_POINTER_STATE,
                    "entry pointer " + rootVariable + " is uninitialized", path, null);
        }
        return root instanceof PointerValue.NullPtr ? null : ((PointerValue.KnownPtr) root).address();
    }

    private static LinkedHashMap<Integer, String> discoverObjects(
            int rootAddress,
            MappingResult mapping) {
        var ids = new LinkedHashMap<Integer, String>();
        var queue = new ArrayDeque<Integer>();
        ids.put(rootAddress, "object_1");
        queue.add(rootAddress);
        while (!queue.isEmpty()) {
            int address = queue.removeFirst();
            Map<String, PointerValue> links = mapping.inputStructure().get(address).pointerFields();
            for (FieldModel field : mapping.structure().pointerFields()) {
                if (!(links.get(field.name()) instanceof PointerValue.KnownPtr known)) continue;
                int target = known.address();
                if (!ids.containsKey(target)) {
                    ids.put(target, "object_" + (ids.size() + 1));
                    queue.addLast(target);
                }
            }
        }
        return ids;
    }

    private static GeneratedTestData.HeapObject materializeObject(
            int address,
            String objectId,
            Map<Integer, String> objectIds,
            MappingResult mapping) {
        MemoryObject state = mapping.inputStructure().get(address);
        var scalars = new LinkedHashMap<String, GeneratedTestData.ScalarValue>();
        for (FieldModel field : mapping.structure().integerFields()) {
            Integer witnessed = state.scalarFields().get(field.name());
            scalars.put(field.name(), witnessed == null
                    ? new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)
                    : new GeneratedTestData.ScalarValue(witnessed, BACKEND_WITNESS));
        }

        var pointers = new LinkedHashMap<String, GeneratedTestData.PointerValue>();
        for (FieldModel field : mapping.structure().pointerFields()) {
            PointerValue link = state.pointerFields().get(field.name());
            if (link == null || link instanceof PointerValue.UnknownPtr) {
                pointers.put(field.name(), new GeneratedTestData.NullPointer(
                        UNCONSTRAINED_DEFAULT));
            } else if (link instanceof PointerValue.NullPtr) {
                pointers.put(field.name(), new GeneratedTestData.NullPointer(BACKEND_WITNESS));
            } else if (link instanceof PointerValue.KnownPtr known) {
                String targetId = objectIds.get(known.address());
                if (targetId == null) {
                    throw new GeneratedTestDataException(
                            Reason.DANGLING_INPUT_REFERENCE,
                            "pointer field references unmaterialized pseudo-address "
                                    + known.address());
                }
                pointers.put(field.name(), new GeneratedTestData.ObjectReference(
                        targetId, BACKEND_WITNESS));
            } else {
                throw new GeneratedTestDataException(
                        Reason.UNSUPPORTED_POINTER_STATE,
                        "input structure object " + address + " field " + field.name()
                                + " holds an uninitialized pointer");
            }
        }
        return new GeneratedTestData.HeapObject(
                objectId, mapping.structure().name(), scalars, pointers);
    }

    private static void validateWitnessObjects(ExtractedPath path, MappingResult mapping) {
        Set<Integer> outside = new TreeSet<>(mapping.objects().keySet());
        outside.removeAll(mapping.inputStructure().keySet());
        List<Integer> unsupported = outside.stream()
                .filter(address -> mapping.object(address) == null
                        || mapping.object(address).origin() != MemoryOrigin.AUTOMATIC)
                .toList();
        if (!unsupported.isEmpty()) {
            throw failure(Reason.UNRESOLVED_INPUT_ADDRESS,
                    "supported replay contains objects outside the input-address set"
                            + " that are not automatic local objects: " + unsupported,
                    path, null);
        }
    }

    private static GeneratedTestData.GenerationMetadata metadata(
            ExtractedPath path,
            MappingResult mapping,
            Map<String, Integer> addresses) {
        return new GeneratedTestData.GenerationMetadata(
                mapping.status(), mapping.violationKind(), mapping.terminalOperationIndex(),
                addresses, path.provenance());
    }

    private static GeneratedTestDataException failure(
            Reason reason,
            String message,
            ExtractedPath path,
            Integer operationIndex) {
        OperationProvenance provenance = operationIndex == null
                        || operationIndex < 0
                        || operationIndex >= path.provenance().size()
                ? null : path.provenance().get(operationIndex);
        return new GeneratedTestDataException(reason, message, operationIndex, provenance);
    }

    private static String normalize(String expression) {
        return expression.replace("->", ".").strip().replaceAll("\\s+", " ");
    }

    private static void validateConstraintPreflight(
            String expression,
            PointerPreflight preflight,
            ExtractedPath path,
            int index) {
        var match = CONSTRAINT.matcher(normalize(expression));
        if (!match.matches()) return;
        String left = match.group("left").strip();
        String right = match.group("right").strip();
        String operator = match.group("operator");
        boolean numeric = INTEGER.matcher(left).matches() || INTEGER.matcher(right).matches();
        if (numeric) {
            if ("!=".equals(operator)) {
                throw failure(Reason.UNSUPPORTED_CONSTRAINT,
                        "numeric disequality is unsupported", path, index);
            }
            preflight.markFieldBaseKnown(left);
            preflight.markFieldBaseKnown(right);
            return;
        }

        preflight.markFieldBaseKnown(left);
        preflight.markFieldBaseKnown(right);
        if ("==".equals(operator)) {
            if (preflight.requiresUnsupportedEquality(left, right)) {
                throw failure(Reason.BACKEND_ALIAS_REFINEMENT_UNSUPPORTED,
                        "backend cannot refine independently materialized pointers by equality",
                        path, index);
            }
            preflight.recordEquality(left, right);
        } else {
            preflight.recordInequality(left, right);
        }
    }

    private static final class PointerPreflight {
        private final Set<String> known = new HashSet<>(Set.of("NULL"));
        private final Map<String, Set<String>> equalities = new HashMap<>();
        private final Set<PointerPair> inequalities = new HashSet<>();

        private void assign(String destination, String source) {
            markFieldBaseKnown(source);
            markKnown(source);
            markKnown(destination);
            connect(destination, source);
        }

        private void store(String destination, String source, StructureModel structure) {
            markFieldBaseKnown(destination);
            String field = destination.substring(destination.indexOf('.') + 1);
            if (structure.requireField(field).kind() == FieldModel.Kind.POINTER) {
                assign(destination, source);
            }
        }

        private void markKnown(String term) {
            if (NAME.matcher(term).matches() || FIELD.matcher(term).matches()
                    || "NULL".equals(term)) {
                known.addAll(component(term));
            }
        }

        private void markFieldBaseKnown(String term) {
            int separator = term.indexOf('.');
            if (separator > 0 && FIELD.matcher(term).matches()) {
                markKnown(term.substring(0, separator));
            }
        }

        private boolean requiresUnsupportedEquality(String left, String right) {
            return !left.equals(right)
                    && known.contains(left)
                    && known.contains(right)
                    && !connected(left, right)
                    && !inequalities.contains(new PointerPair(left, right));
        }

        private void recordEquality(String left, String right) {
            boolean materialized = known.contains(left)
                    || known.contains(right)
                    || FIELD.matcher(left).matches()
                    || FIELD.matcher(right).matches();
            connect(left, right);
            if (materialized) {
                known.addAll(component(left));
            }
        }

        private void recordInequality(String left, String right) {
            inequalities.add(new PointerPair(left, right));
            if ("NULL".equals(left)) {
                markKnown(right);
                return;
            }
            if ("NULL".equals(right)) {
                markKnown(left);
                return;
            }
            boolean leftVariable = NAME.matcher(left).matches();
            boolean rightVariable = NAME.matcher(right).matches();
            if (leftVariable && rightVariable) return;
            boolean leftKnown = known.contains(left);
            boolean rightKnown = known.contains(right);
            if (!leftKnown && !rightKnown) {
                markKnown(left);
            } else {
                markKnown(left);
                markKnown(right);
            }
        }

        private void connect(String left, String right) {
            equalities.computeIfAbsent(left, ignored -> new HashSet<>()).add(right);
            equalities.computeIfAbsent(right, ignored -> new HashSet<>()).add(left);
        }

        private boolean connected(String left, String right) {
            return component(left).contains(right);
        }

        private Set<String> component(String start) {
            var result = new HashSet<String>();
            var queue = new ArrayDeque<String>();
            queue.add(start);
            while (!queue.isEmpty()) {
                String term = queue.removeFirst();
                if (!result.add(term)) continue;
                queue.addAll(equalities.getOrDefault(term, Set.of()));
            }
            return result;
        }
    }

    private record PointerPair(String first, String second) {
        private PointerPair {
            if (first.compareTo(second) > 0) {
                String swap = first;
                first = second;
                second = swap;
            }
        }
    }
}
