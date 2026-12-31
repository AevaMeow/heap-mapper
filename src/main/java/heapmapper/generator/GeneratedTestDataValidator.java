package heapmapper.generator;

import heapmapper.extractor.ExtractedPath;
import heapmapper.extractor.OperationPhase;
import heapmapper.model.AllocationFamily;
import heapmapper.model.FieldModel;
import heapmapper.model.LifetimeState;
import heapmapper.model.MappingResult;
import heapmapper.model.MemoryObject;
import heapmapper.model.MemoryOrigin;
import heapmapper.model.PathOperation;
import heapmapper.model.PointerValue;
import heapmapper.model.ResultStatus;
import heapmapper.model.ViolationKind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS;
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT;
import static heapmapper.generator.GeneratedTestDataException.Reason;

/** Independently checks a generated object graph and evaluates its supported path. */
public final class GeneratedTestDataValidator {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern INTEGER = Pattern.compile("[+-]?\\d+");
    private static final Pattern FIELD = Pattern.compile(
            "(?<base>[A-Za-z_][A-Za-z0-9_]*)\\.(?<field>[A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern CONSTRAINT = Pattern.compile(
            "(?<left>.+?)\\s*(?<operator>==|!=)\\s*(?<right>.+?)");

    public void validate(
            GeneratedTestData data,
            ExtractedPath path,
            MappingResult mapping) {
        Objects.requireNonNull(data, "generated test data");
        Objects.requireNonNull(path, "extracted path");
        Objects.requireNonNull(mapping, "address mapper result");
        Map<String, GeneratedTestData.HeapObject> objects = validateStructure(
                data, inputFamily(mapping));
        validateMetadata(data, path, mapping, objects);
        validateConstraints(data, path, mapping, objects);
        InputStructureValidator.validateEntryConsistency(data, mapping);
    }

    public Map<String, GeneratedTestData.HeapObject> validateStructure(
            GeneratedTestData data) {
        return validateStructure(data, AllocationFamily.MALLOC);
    }

    public Map<String, GeneratedTestData.HeapObject> validateStructure(
            GeneratedTestData data,
            AllocationFamily inputFamily) {
        Objects.requireNonNull(data, "generated test data");
        Objects.requireNonNull(inputFamily, "input allocation family");
        var objects = new LinkedHashMap<String, GeneratedTestData.HeapObject>();
        Set<String> scalarFields = fieldNames(data.structure().integerFields());
        Set<String> pointerFields = fieldNames(data.structure().pointerFields());
        for (GeneratedTestData.HeapObject object : data.objects()) {
            if (objects.putIfAbsent(object.id(), object) != null) {
                throw invalid(Reason.INCONSISTENT_OBJECT_IDENTITY,
                        "duplicate generated object id " + object.id(), null, null);
            }
            if (!data.structure().name().equals(object.structureType())) {
                throw invalid(Reason.STRUCTURE_MISMATCH,
                        "object " + object.id() + " has incompatible type "
                                + object.structureType(), null, null);
            }
            if (!object.scalarFields().keySet().equals(scalarFields)
                    || !object.pointerFields().keySet().equals(pointerFields)) {
                throw invalid(Reason.INCOMPLETE_INITIAL_STATE,
                        "object " + object.id() + " does not initialize every declared field",
                        null, null);
            }
        }
        for (GeneratedTestData.HeapObject object : data.objects()) {
            for (GeneratedTestData.PointerValue pointer : object.pointerFields().values()) {
                if (pointer instanceof GeneratedTestData.ObjectReference reference
                        && !objects.containsKey(reference.objectId())) {
                    throw invalid(Reason.DANGLING_INPUT_REFERENCE,
                            "object " + object.id() + " references missing object "
                                    + reference.objectId(), null, null);
                }
            }
        }

        InputStructureValidator.validateGeneratedStructure(data, objects, inputFamily);
        return Map.copyOf(objects);
    }

    private static AllocationFamily inputFamily(MappingResult mapping) {
        return mapping.inputStructure().values().stream()
                .map(MemoryObject::allocationFamily)
                .findFirst()
                .orElse(AllocationFamily.MALLOC);
    }

    private static void validateMetadata(
            GeneratedTestData data,
            ExtractedPath path,
            MappingResult mapping,
            Map<String, GeneratedTestData.HeapObject> objects) {
        if (!data.structure().equals(path.document().structure())
                || !data.structure().equals(mapping.structure())
                || !data.rootVariable().equals(path.document().entryPointer())
                || !data.rootVariable().equals(mapping.rootVariable())
                || !data.targetFunction().equals(path.document().targetFunction())
                || !data.targetFunction().equals(mapping.targetFunction())) {
            throw invalid(Reason.STRUCTURE_MISMATCH,
                    "generated model, path, and backend contracts differ", null, null);
        }
        GeneratedTestData.GenerationMetadata metadata = data.metadata();
        if (metadata.replayStatus() != mapping.status()
                || metadata.replayViolationKind() != mapping.violationKind()
                || !Objects.equals(metadata.terminalOperationIndex(),
                        mapping.terminalOperationIndex())
                || !metadata.operationProvenance().equals(path.provenance())) {
            throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                    "generation metadata differs from backend replay", null, null);
        }
        if (!metadata.witnessPseudoAddresses().keySet().equals(objects.keySet())
                || new HashSet<>(metadata.witnessPseudoAddresses().values()).size()
                        != metadata.witnessPseudoAddresses().size()
                || !new HashSet<>(metadata.witnessPseudoAddresses().values())
                        .equals(mapping.inputStructure().keySet())) {
            throw invalid(Reason.INCONSISTENT_OBJECT_IDENTITY,
                    "logical object identities do not map one-to-one to input addresses",
                    null, null);
        }
        if (!expectedConstraints(path).equals(mapping.constraints())) {
            throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                    "backend constraint trace differs from translated path", null, null);
        }
    }

    private static void validateConstraints(
            GeneratedTestData data,
            ExtractedPath path,
            MappingResult mapping,
            Map<String, GeneratedTestData.HeapObject> objects) {
        Replay replay = new Replay(data, path, mapping, objects);
        replay.variables.define(data.rootVariable(), data.root());
        ReplayViolation observed = null;

        for (int index = 0; index < path.document().operations().size(); index++) {
            try {
                replay.execute(path.document().operations().get(index), index);
            } catch (ReplayViolation violation) {
                observed = violation;
                if (path.provenance().get(index).phase() != OperationPhase.TARGET_OPERATION) {
                    throw invalid(Reason.CONSTRAINT_VALIDATION_FAILED,
                            "concrete replay fails before target: " + violation.getMessage(),
                            path, index);
                }
                break;
            }
        }

        if (observed == null && mapping.status() != ResultStatus.SAFE) {
            throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                    "concrete replay does not reproduce backend violation", path, null);
        }
        if (observed != null
                && (mapping.status() != ResultStatus.VIOLATION
                        || observed.kind != mapping.violationKind()
                        || observed.operationIndex != mapping.terminalOperationIndex())) {
            throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                    "concrete replay violation differs from backend result", path,
                    observed.operationIndex);
        }
        replay.validateTerminalStates(mapping);
        replay.validateEnvironment(mapping);
    }

    private static List<String> expectedConstraints(ExtractedPath path) {
        var result = new ArrayList<String>();
        path.document().operations().forEach(operation -> {
            if (operation instanceof PathOperation.Constraint constraint) {
                result.add(normalize(constraint.expr()));
            }
        });
        return result;
    }

    private static Set<String> fieldNames(List<FieldModel> fields) {
        var result = new LinkedHashSet<String>();
        fields.forEach(field -> result.add(field.name()));
        return result;
    }

    private static boolean samePointer(Object first, Object second) {
        if (first instanceof GeneratedTestData.NullPointer) {
            return second instanceof GeneratedTestData.NullPointer;
        }
        if (first instanceof GeneratedTestData.ObjectReference reference) {
            return second instanceof GeneratedTestData.ObjectReference other
                    && reference.objectId().equals(other.objectId());
        }
        return first instanceof LocalPointer local
                && second instanceof LocalPointer other && local.address() == other.address();
    }

    private static Term parseTerm(String expression) {
        String normalized = normalize(expression);
        if ("NULL".equals(normalized)) return new NullTerm();
        if (INTEGER.matcher(normalized).matches()) {
            try {
                return new IntTerm(Integer.parseInt(normalized));
            } catch (NumberFormatException error) {
                throw new GeneratedTestDataException(
                        Reason.UNSUPPORTED_CONSTRAINT,
                        "integer literal is outside backend range: " + normalized);
            }
        }
        var field = FIELD.matcher(normalized);
        if (field.matches()) return new FieldTerm(field.group("base"), field.group("field"));
        if (NAME.matcher(normalized).matches()) return new VarTerm(normalized);
        throw new GeneratedTestDataException(
                Reason.UNSUPPORTED_CONSTRAINT,
                "unsupported concrete expression term: " + expression);
    }

    private static String normalize(String expression) {
        return expression.replace("->", ".").strip().replaceAll("\\s+", " ");
    }

    private static GeneratedTestDataException invalid(
            Reason reason,
            String message,
            ExtractedPath path,
            Integer index) {
        return exception(reason, message, path, index);
    }

    private static GeneratedTestDataException unsupported(
            Reason reason,
            String message,
            ExtractedPath path,
            Integer index) {
        return exception(reason, message, path, index);
    }

    private static GeneratedTestDataException exception(
            Reason reason,
            String message,
            ExtractedPath path,
            Integer index) {
        return new GeneratedTestDataException(
                reason,
                message,
                index,
                path == null || index == null ? null : path.provenance().get(index));
    }

    private sealed interface Term permits NullTerm, IntTerm, VarTerm, FieldTerm {}

    private record NullTerm() implements Term {}

    private record IntTerm(int value) implements Term {}

    private record VarTerm(String name) implements Term {}

    private record FieldTerm(String base, String field) implements Term {}

    private record LocalPointer(int address) {}

    private static final class LocalObject {
        private final int address;
        private boolean expired;

        private LocalObject(int address) {
            this.address = address;
        }
    }

    private record ReplayObject(GeneratedTestData.HeapObject heap, Integer localAddress) {

        private String key() {
            return heap != null ? heap.id() : "local:" + localAddress;
        }
    }

    private static final class ReplayScope {
        private final List<Integer> objects = new ArrayList<>();
        private final List<String> variables = new ArrayList<>();
    }

    private static final class ReplayVariables {
        private final Map<String, Object> values = new LinkedHashMap<>();
        private final Set<String> uninitialized = new HashSet<>();

        private void define(String name, Object value) {
            values.put(name, value);
            uninitialized.remove(name);
        }

        private void declare(String name, PointerValue initial) {
            if (initial instanceof PointerValue.NullPtr) {
                define(name, new GeneratedTestData.NullPointer(BACKEND_WITNESS));
                return;
            }
            values.remove(name);
            if (initial instanceof PointerValue.UninitializedPtr) {
                uninitialized.add(name);
            } else {
                uninitialized.remove(name);
            }
        }

        private void remove(String name) {
            values.remove(name);
            uninitialized.remove(name);
        }

        private Object value(String name) {
            return values.get(name);
        }

        private boolean isUninitialized(String name) {
            return uninitialized.contains(name);
        }

        private Set<String> names() {
            return values.keySet();
        }
    }

    private static final class FieldStores {
        private final Map<String, Map<String, Object>> pointers = new HashMap<>();
        private final Map<String, Map<String, GeneratedTestData.ScalarValue>> scalars =
                new HashMap<>();

        private Object pointer(ReplayObject object, String field) {
            Object stored = pointers.getOrDefault(object.key(), Map.of()).get(field);
            if (stored != null) return stored;
            return object.heap() == null ? null : object.heap().pointerFields().get(field);
        }

        private GeneratedTestData.ScalarValue scalar(ReplayObject object, String field) {
            GeneratedTestData.ScalarValue stored =
                    scalars.getOrDefault(object.key(), Map.of()).get(field);
            if (stored != null) return stored;
            return object.heap() != null
                    ? object.heap().scalarFields().get(field)
                    : new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT);
        }

        private void storePointer(ReplayObject object, String field, Object value) {
            pointers.computeIfAbsent(object.key(), ignored -> new HashMap<>()).put(field, value);
        }

        private void storeScalar(
                ReplayObject object, String field, GeneratedTestData.ScalarValue value) {
            scalars.computeIfAbsent(object.key(), ignored -> new HashMap<>()).put(field, value);
        }
    }

    private static final class Replay {
        private final GeneratedTestData data;
        private final ExtractedPath path;
        private final MappingResult mapping;
        private final Map<String, GeneratedTestData.HeapObject> objects;
        private final ReplayVariables variables = new ReplayVariables();
        private final Set<String> freed = new HashSet<>();
        private final FieldStores stores = new FieldStores();
        private final Map<Integer, LocalObject> locals = new LinkedHashMap<>();
        private final List<MemoryObject> automaticObjects;
        private final Deque<ReplayScope> scopes = new ArrayDeque<>();

        private Replay(
                GeneratedTestData data,
                ExtractedPath path,
                MappingResult mapping,
                Map<String, GeneratedTestData.HeapObject> objects) {
            this.data = data;
            this.path = path;
            this.mapping = mapping;
            this.objects = objects;
            automaticObjects = mapping.objects().values().stream()
                    .filter(object -> object.origin() == MemoryOrigin.AUTOMATIC)
                    .sorted(Comparator.comparingInt(MemoryObject::address))
                    .toList();
            scopes.push(new ReplayScope());
        }

        private void execute(PathOperation operation, int index) {
            switch (operation) {
                case PathOperation.Constraint(var expression) -> evaluateConstraint(expression, index);
                case PathOperation.Assign(var lhs, var rhs) -> {
                    if (NAME.matcher(lhs).matches()) {
                        variables.define(lhs, evaluatePointer(parseTerm(rhs), true, index));
                    } else {
                        storeField(lhs, rhs, index);
                    }
                }
                case PathOperation.Free(var variable) -> free(variable, "free", index);
                case PathOperation.Delete(var variable) -> free(variable, "delete", index);
                case PathOperation.DeleteArray(var variable) -> free(variable, "delete[]", index);
                case PathOperation.Deref(var expression) -> dereference(expression, index);
                case PathOperation.Malloc ignored -> throw unsupported(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "validator cannot replay runtime allocation", path, index);
                case PathOperation.Calloc ignored -> throw unsupported(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "validator cannot replay runtime allocation", path, index);
                case PathOperation.New ignored -> throw unsupported(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "validator cannot replay runtime allocation", path, index);
                case PathOperation.NewArray ignored -> throw unsupported(
                        Reason.RUNTIME_ALLOCATION_UNSUPPORTED,
                        "validator cannot replay runtime allocation", path, index);
                case PathOperation.Declare(var variable, var initial) -> {
                    variables.declare(variable, initial);
                    scopes.peek().variables.add(variable);
                }
                case PathOperation.AddrOf(var variable, var origin) -> localObject(variable, origin, index);
                case PathOperation.EnterScope ignored -> scopes.push(new ReplayScope());
                case PathOperation.LeaveScope ignored -> leaveScope(index);
            }
        }

        private void localObject(String variable, MemoryOrigin origin, int index) {
            if (locals.size() >= automaticObjects.size()) {
                throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                        "local object " + variable + " has no backend object", path, index);
            }
            MemoryObject object = automaticObjects.get(locals.size());
            if (object.origin() != origin) {
                throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                        "local object " + variable + " has origin " + object.origin()
                                + " in the backend, not " + origin, path, index);
            }
            locals.put(object.address(), new LocalObject(object.address()));
            scopes.peek().objects.add(object.address());
            scopes.peek().variables.add(variable);
            variables.define(variable, new LocalPointer(object.address()));
        }

        private void leaveScope(int index) {
            if (scopes.size() <= 1) {
                throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                        "scope exit without a matching scope entry", path, index);
            }
            ReplayScope scope = scopes.pop();
            scope.objects.forEach(address -> locals.get(address).expired = true);
            scope.variables.forEach(variables::remove);
        }

        private void storeField(String lhs, String rhs, int index) {
            var destination = FIELD.matcher(normalize(lhs));
            if (!destination.matches()) {
                throw unsupported(Reason.UNSUPPORTED_CONSTRAINT,
                        "unsupported assignment destination " + lhs, path, index);
            }
            String field = destination.group("field");
            Term source = parseTerm(rhs);
            if (data.structure().requireField(field).kind() == FieldModel.Kind.INT) {
                int value;
                if (source instanceof IntTerm literal) {
                    value = literal.value;
                } else if (source instanceof FieldTerm origin) {
                    data.structure().requireIntegerField(origin.field);
                    GeneratedTestData.ScalarValue copied = evaluateScalar(origin, index);
                    if (copied.origin() != BACKEND_WITNESS) {
                        throw invalid(Reason.MISSING_REQUIRED_SCALAR_VALUE,
                                "integer field copy requires a backend witness value", path, index);
                    }
                    value = copied.value();
                } else {
                    throw unsupported(Reason.UNSUPPORTED_CONSTRAINT,
                            "integer field store requires an integer value", path, index);
                }
                stores.storeScalar(requireLiveObject(destination.group("base"), index), field,
                        new GeneratedTestData.ScalarValue(value, BACKEND_WITNESS));
                return;
            }
            data.structure().requirePointerField(field);
            Object pointer = evaluatePointer(source, true, index);
            stores.storePointer(requireLiveObject(destination.group("base"), index), field, pointer);
        }

        private void evaluateConstraint(String expression, int index) {
            String normalized = normalize(expression);
            var match = CONSTRAINT.matcher(normalized);
            if (!match.matches()) {
                throw unsupported(Reason.UNSUPPORTED_CONSTRAINT,
                        "unsupported constraint expression " + expression, path, index);
            }
            Term left = parseTerm(match.group("left"));
            Term right = parseTerm(match.group("right"));
            String operator = match.group("operator");
            boolean numeric = left instanceof IntTerm || right instanceof IntTerm;
            if (numeric) {
                if (!"==".equals(operator)) {
                    throw unsupported(Reason.UNSUPPORTED_CONSTRAINT,
                            "numeric disequality is unsupported", path, index);
                }
                FieldTerm field = left instanceof FieldTerm value
                        ? value : right instanceof FieldTerm value ? value : null;
                IntTerm literal = left instanceof IntTerm value
                        ? value : right instanceof IntTerm value ? value : null;
                if (field == null || literal == null) {
                    throw unsupported(Reason.UNSUPPORTED_CONSTRAINT,
                            "numeric constraint requires one field and one integer", path, index);
                }
                GeneratedTestData.ScalarValue actual = evaluateScalar(field, index);
                if (actual.origin() != BACKEND_WITNESS) {
                    throw invalid(Reason.MISSING_REQUIRED_SCALAR_VALUE,
                            "required scalar field has no backend witness value", path, index);
                }
                if (actual.value() != literal.value) {
                    throw invalid(Reason.CONSTRAINT_VALIDATION_FAILED,
                            "generated scalar value violates " + normalized, path, index);
                }
                return;
            }

            Object leftValue = evaluatePointer(left, true, index);
            Object rightValue = evaluatePointer(right, true, index);
            boolean equal = samePointer(leftValue, rightValue);
            if (("==".equals(operator) && !equal) || ("!=".equals(operator) && equal)) {
                throw invalid(Reason.CONSTRAINT_VALIDATION_FAILED,
                        "generated pointer values violate " + normalized, path, index);
            }
        }

        private Object evaluatePointer(Term term, boolean required, int index) {
            return switch (term) {
                case NullTerm ignored -> new GeneratedTestData.NullPointer(BACKEND_WITNESS);
                case VarTerm(var name) -> variableValue(name, "runtime variable", index);
                case FieldTerm(var base, var field) -> {
                    data.structure().requirePointerField(field);
                    ReplayObject object = requireLiveObject(base, index);
                    Object value = stores.pointer(object, field);
                    if (value == null) {
                        throw unsupported(Reason.UNSUPPORTED_POINTER_STATE,
                                "pointer field " + base + "." + field
                                        + " of a local object is not defined on the path", path, index);
                    }
                    if (required && !(value instanceof LocalPointer)
                            && ((GeneratedTestData.PointerValue) value).origin() != BACKEND_WITNESS) {
                        throw invalid(Reason.MISSING_POINTER_RELATION,
                                "required pointer field has no backend witness relation: "
                                        + base + "." + field, path, index);
                    }
                    yield value;
                }
                case IntTerm ignored -> throw unsupported(Reason.UNSUPPORTED_CONSTRAINT,
                        "integer cannot be evaluated as a pointer", path, index);
            };
        }

        private GeneratedTestData.ScalarValue evaluateScalar(FieldTerm term, int index) {
            data.structure().requireIntegerField(term.field);
            ReplayObject object = requireLiveObject(term.base, index);
            return stores.scalar(object, term.field);
        }

        private ReplayObject requireLiveObject(String variable, int index) {
            Object pointer = variableValue(variable, "runtime variable", index);
            if (pointer instanceof GeneratedTestData.NullPointer) {
                throw new ReplayViolation(ViolationKind.NULL_DEREFERENCE, index,
                        "dereference of NULL pointer " + variable);
            }
            if (pointer instanceof LocalPointer local) {
                LocalObject object = locals.get(local.address());
                if (object == null) {
                    throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                            "local object " + local.address() + " is absent from the replay", path, index);
                }
                if (object.expired) {
                    throw new ReplayViolation(ViolationKind.USE_AFTER_SCOPE_EXIT, index,
                            "dereference after the scope of the object ended for pointer " + variable);
                }
                return new ReplayObject(null, local.address());
            }
            String objectId = ((GeneratedTestData.ObjectReference) pointer).objectId();
            if (freed.contains(objectId)) {
                throw new ReplayViolation(ViolationKind.USE_AFTER_FREE, index,
                        "dereference after free of pointer " + variable);
            }
            GeneratedTestData.HeapObject object = objects.get(objectId);
            if (object == null) {
                throw invalid(Reason.DANGLING_INPUT_REFERENCE,
                        "pointer references missing object " + objectId, path, index);
            }
            return new ReplayObject(object, null);
        }

        private void free(String variable, String operation, int index) {
            Object pointer = variableValue(variable, operation + " argument", index);
            if (pointer instanceof GeneratedTestData.NullPointer) return;
            if (pointer instanceof LocalPointer) {
                throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                        operation + " of the local object behind " + variable
                                + " is not a heap deallocation",
                        path, index);
            }
            String objectId = ((GeneratedTestData.ObjectReference) pointer).objectId();
            MemoryObject backend = mapping.object(
                    data.metadata().witnessPseudoAddresses().get(objectId));
            AllocationFamily required = switch (operation) {
                case "free" -> AllocationFamily.MALLOC;
                case "delete" -> AllocationFamily.NEW_SCALAR;
                default -> AllocationFamily.NEW_ARRAY;
            };
            if (backend == null || backend.allocationFamily() != required) {
                throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                        operation + " of the input object " + objectId + " of the "
                                + (backend == null ? "absent" : backend.allocationFamily().toString())
                                + " family does not match its allocation family", path, index);
            }
            if (!freed.add(objectId)) {
                throw new ReplayViolation(ViolationKind.DOUBLE_FREE, index,
                        "double " + operation + " of pointer " + variable);
            }
        }

        private void dereference(String expression, int index) {
            Term term = parseTerm(expression);
            if (!(term instanceof FieldTerm field)) {
                throw unsupported(Reason.UNSUPPORTED_CONSTRAINT,
                        "deref requires a one-level field expression", path, index);
            }
            data.structure().requireField(field.field);
            requireLiveObject(field.base, index);
        }

        private Object variableValue(String name, String role, int index) {
            if (variables.isUninitialized(name)) {
                throw new ReplayViolation(ViolationKind.UNINITIALIZED_POINTER_USE, index,
                        "use of uninitialized pointer " + name);
            }
            Object value = variables.value(name);
            if (value == null) {
                throw invalid(Reason.MISSING_POINTER_RELATION,
                        role + " has no concrete pointer value: " + name, path, index);
            }
            return value;
        }

        private void validateTerminalStates(MappingResult mapping) {
            for (Map.Entry<String, Integer> entry
                    : data.metadata().witnessPseudoAddresses().entrySet()) {
                MemoryObject object = mapping.object(entry.getValue());
                if (object == null || freed.contains(entry.getKey())
                        != (object.lifetime() == LifetimeState.EXPIRED)) {
                    throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                            "terminal object lifetime differs from concrete replay for "
                                    + entry.getKey(), path, null);
                }
            }
            for (LocalObject local : locals.values()) {
                MemoryObject object = mapping.object(local.address);
                if (object == null || local.expired != (object.lifetime() == LifetimeState.EXPIRED)) {
                    throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                            "terminal object lifetime differs from concrete replay for local object "
                                    + local.address, path, null);
                }
            }
        }

        private void validateEnvironment(MappingResult mapping) {
            var addressToObject = new HashMap<Integer, String>();
            data.metadata().witnessPseudoAddresses().forEach(
                    (objectId, address) -> addressToObject.put(address, objectId));
            var concrete = new HashSet<String>();
            mapping.variables().forEach((name, value) -> {
                if (value instanceof PointerValue.NullPtr || value instanceof PointerValue.KnownPtr) {
                    concrete.add(name);
                }
            });
            if (!variables.names().equals(concrete)) {
                throw invalid(Reason.BACKEND_RESULT_MISMATCH,
                        "concrete replay variables differ from backend environment", path, null);
            }
            for (Map.Entry<String, PointerValue> entry : mapping.variables().entrySet()) {
                String name = entry.getKey();
                Object actual = variables.value(name);
                boolean matches;
                if (entry.getValue() instanceof PointerValue.NullPtr) {
                    matches = actual instanceof GeneratedTestData.NullPointer;
                } else if (entry.getValue() instanceof PointerValue.KnownPtr known) {
                    if (locals.containsKey(known.address())) {
                        matches = actual instanceof LocalPointer local
                                && local.address() == known.address();
                    } else {
                        matches = actual instanceof GeneratedTestData.ObjectReference reference
                                && Objects.equals(reference.objectId(), addressToObject.get(known.address()));
                    }
                } else {
                    matches = actual == null;
                }
                if (!matches) {
                    throw invalid(Reason.INCONSISTENT_OBJECT_IDENTITY,
                            "concrete variable identity differs from backend for " + name, path, null);
                }
            }
        }
    }

    private static final class ReplayViolation extends RuntimeException {
        private final ViolationKind kind;
        private final int operationIndex;

        private ReplayViolation(ViolationKind kind, int operationIndex, String message) {
            super(message);
            this.kind = kind;
            this.operationIndex = operationIndex;
        }
    }
}
