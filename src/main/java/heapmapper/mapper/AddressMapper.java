package heapmapper.mapper;

import heapmapper.extractor.OperationPhase;
import heapmapper.model.*;

import java.util.*;
import java.util.regex.Pattern;

public final class AddressMapper {

    private static final Pattern NAME_RE =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern FIELD_RE =
            Pattern.compile("^(?<base>[A-Za-z_][A-Za-z0-9_]*)(?:\\.|->)(?<field>[A-Za-z_][A-Za-z0-9_]*)$");
    private static final Pattern INT_RE =
            Pattern.compile("^[+-]?\\d+$");
    private static final Pattern CONSTRAINT_RE =
            Pattern.compile("^(?<left>.+?)\\s*(?<op>==|!=)\\s*(?<right>.+?)$");

    private final String rootVariable;
    private final String targetFunction;
    private final StructureModel structure;
    private final AllocationFamily inputFamily;

    private final Map<String, PointerValue> env = new LinkedHashMap<>();
    private final Map<Integer, MemoryObject> objects = new LinkedHashMap<>();
    private final Map<Integer, MemoryObject> entryObjects = new LinkedHashMap<>();
    private final Set<Integer> provisionalAddresses = new LinkedHashSet<>();
    private final Set<String> runtimeStores = new HashSet<>();
    private final List<String> constraints = new ArrayList<>();

    private final Set<String> declaredVariables = new LinkedHashSet<>();
    private final List<String[]> aliases = new ArrayList<>();
    private final Set<Set<String>> inequalities = new HashSet<>();
    private final Deque<Scope> scopes = new ArrayDeque<>();
    private final Set<String> outOfScope = new HashSet<>();
    private PointerValue entryPointer;
    private boolean entryPointerRecorded;
    private boolean entryPointerObscured;

    private int nextAddress = 1;
    private ResultStatus resultStatus = ResultStatus.SAFE;
    private ViolationKind violationKind;
    private String diagnostic = "";
    private Integer terminalOperationIndex;

    public AddressMapper() {
        this("p", "target_function", StructureModel.defaultNode());
    }

    public AddressMapper(String rootVariable, String targetFunction) {
        this(rootVariable, targetFunction, StructureModel.defaultNode());
    }

    public AddressMapper(
            String rootVariable,
            String targetFunction,
            StructureModel structure) {
        this(rootVariable, targetFunction, structure, AllocationFamily.MALLOC);
    }

    public AddressMapper(
            String rootVariable,
            String targetFunction,
            StructureModel structure,
            AllocationFamily inputFamily) {
        this.rootVariable = rootVariable;
        this.targetFunction = targetFunction;
        this.structure = Objects.requireNonNull(structure, "structure");
        this.inputFamily = Objects.requireNonNull(inputFamily, "input allocation family");
        if (inputFamily != AllocationFamily.MALLOC && inputFamily != AllocationFamily.NEW_SCALAR) {
            throw new IllegalArgumentException(
                    "input objects must have the MALLOC or NEW_SCALAR allocation family: "
                            + inputFamily);
        }
        scopes.push(new Scope());
    }

    public MappingResult processPath(List<PathOperation> operations) {
        return processPath(operations, null);
    }

    public MappingResult processPath(
            List<PathOperation> operations, List<OperationPhase> phases) {
        if (phases != null && phases.size() != operations.size()) {
            throw new IllegalArgumentException("operation phases must describe every operation");
        }
        for (int index = 0; index < operations.size(); index++) {
            boolean executed = phases != null
                    && phases.get(index) != OperationPhase.INITIAL_STATE_CONSTRAINT;
            try {
                evalOperation(operations.get(index), executed);
            } catch (InfeasiblePathException infeasible) {
                throw infeasible.atOperation(index);
            } catch (UnsupportedMergeException unsupported) {
                throw unsupported.atOperation(index);
            } catch (PathViolationException violation) {
                resultStatus = ResultStatus.VIOLATION;
                violationKind = violation.kind();
                diagnostic = violation.getMessage();
                terminalOperationIndex = index;
                break;
            }
        }
        return buildResult();
    }

    private void evalOperation(PathOperation op, boolean executed) {
        switch (op) {
            case PathOperation.Constraint(var expr) -> applyConstraint(expr);
            case PathOperation.Assign(var lhs, var rhs) -> assign(lhs, rhs, executed);
            case PathOperation.Malloc(var v) -> defineVariable(
                    v, new PointerValue.KnownPtr(allocate(v, AllocationFamily.MALLOC, false)));
            case PathOperation.Calloc(var v) -> defineVariable(
                    v, new PointerValue.KnownPtr(allocate(v, AllocationFamily.MALLOC, true)));
            case PathOperation.New(var v) -> defineVariable(
                    v, new PointerValue.KnownPtr(allocate(v, AllocationFamily.NEW_SCALAR, false)));
            case PathOperation.NewArray(var v) -> defineVariable(
                    v, new PointerValue.KnownPtr(allocate(v, AllocationFamily.NEW_ARRAY, false)));
            case PathOperation.Free(var v) -> deallocate(v, AllocationFamily.MALLOC, "free");
            case PathOperation.Delete(var v) ->
                    deallocate(v, AllocationFamily.NEW_SCALAR, "delete");
            case PathOperation.DeleteArray(var v) ->
                    deallocate(v, AllocationFamily.NEW_ARRAY, "delete[]");
            case PathOperation.Deref(var expr) -> dereference(expr);
            case PathOperation.Declare(var v, var initial) -> declare(v, initial);
            case PathOperation.AddrOf(var v, var origin) -> addrOf(v, origin);
            case PathOperation.EnterScope ignored -> enterScope();
            case PathOperation.LeaveScope ignored -> leaveScope();
        }
    }

    private void addrOf(String variable, MemoryOrigin origin) {
        requireDeclarable(variable, "object");
        int address = nextAddress++;
        MemoryObject created = switch (origin) {
            case AUTOMATIC -> automaticObject(address);
            case STATIC -> MemoryObject.staticObject(address);
            case UNKNOWN -> MemoryObject.unknownOrigin(address);
            case HEAP -> throw new IllegalStateException("heap objects are created by malloc");
        };
        objects.put(address, created);
        if (origin == MemoryOrigin.AUTOMATIC) {
            scopes.peek().automaticObjects.add(address);
        }
        scopes.peek().declarations.add(variable);
        declaredVariables.add(variable);
        outOfScope.remove(variable);
        env.put(variable, new PointerValue.KnownPtr(address));
        obscureEntryPointer(variable);
    }

    private MemoryObject automaticObject(int address) {
        MemoryObject object = MemoryObject.automatic(address);
        for (FieldModel field : structure.pointerFields()) {
            object = object.withPointerField(field.name(), new PointerValue.UninitializedPtr());
        }
        return object;
    }

    private void enterScope() {
        scopes.push(new Scope());
    }

    private void leaveScope() {
        if (scopes.size() <= 1) {
            throw new IllegalArgumentException("scope exit without a matching scope entry");
        }
        Scope scope = scopes.pop();
        for (int address : scope.automaticObjects) {
            MemoryObject object = Objects.requireNonNull(objects.get(address), "object " + address);
            if (object.lifetime() == LifetimeState.LIVE) {
                objects.put(address, object.expire(LifetimeEndReason.SCOPE_EXIT));
            }
        }
        for (String variable : scope.declarations) {
            detach(variable);
            env.remove(variable);
            declaredVariables.remove(variable);
            outOfScope.add(variable);
        }
    }

    private void declare(String variable, PointerValue initial) {
        requireDeclarable(variable, "pointer variable");
        scopes.peek().declarations.add(variable);
        declaredVariables.add(variable);
        outOfScope.remove(variable);
        env.put(variable, initial);
        obscureEntryPointer(variable);
    }

    private void recordEntryPointer(String variable) {
        if (entryPointerRecorded || entryPointerObscured || !variable.equals(rootVariable)) return;
        PointerValue value = env.get(variable);
        if (value == null || isUndetermined(value)) return;
        entryPointerRecorded = true;
        entryPointer = value;
    }

    private void obscureEntryPointer(String variable) {
        if (entryPointerRecorded || !variable.equals(rootVariable)) return;
        entryPointerObscured = true;
    }

    private void requireDeclarable(String variable, String what) {
        if (scopes.peek().declarations.contains(variable)) {
            throw new IllegalArgumentException(what + " is declared twice: " + variable);
        }
        if (declaredVariables.contains(variable)) {
            throw new IllegalArgumentException(
                    what + " shadows a declaration of an outer scope: " + variable);
        }
        if (env.containsKey(variable) || isRelatedBeforeDeclaration(variable)) {
            throw new IllegalArgumentException(
                    what + " is used before its declaration: " + variable);
        }
    }

    private void requireInScope(String variable) {
        if (outOfScope.contains(variable)) {
            throw new IllegalArgumentException(
                    "variable is used after its scope ended: " + variable);
        }
    }

    private boolean isRelatedBeforeDeclaration(String variable) {
        for (String[] pair : aliases) {
            if (pair[0].equals(variable) || pair[1].equals(variable)) return true;
        }
        for (Set<String> pair : inequalities) {
            if (pair.contains(variable)) return true;
        }
        return false;
    }

    private void applyConstraint(String expr) {
        String normalized = normalizeExpr(expr);
        var m = CONSTRAINT_RE.matcher(normalized);
        if (!m.matches()) {
            throw new IllegalArgumentException("unsupported constraint expression: " + expr);
        }
        Term left  = parseTerm(m.group("left"));
        String op  = m.group("op");
        Term right = parseTerm(m.group("right"));
        constraints.add(normalized);
        requireInScope(left);
        requireInScope(right);
        requireInitialized(left);
        requireInitialized(right);
        requireInitializedFields(left, right);

        if (isNumericConstraint(left, right)) {
            applyNumericConstraint(left, op, right);
            return;
        }
        if ("==".equals(op)) {
            applyPointerEquality(left, right);
        } else {
            applyPointerInequality(left, right);
        }
    }

    private void assign(String lhsExpr, String rhsExpr, boolean executed) {
        Term lhs = parseTerm(normalizeExpr(lhsExpr));
        Term rhs = parseTerm(normalizeExpr(rhsExpr));
        switch (lhs) {
            case Term.VarTerm(var name) -> {
                PointerValue value = requireInitialized(readPointer(rhs, true), rhsExpr);
                if (value instanceof PointerValue.UnknownPtr) {
                    value = new PointerValue.KnownPtr(newAddress());
                    writePointer(rhs, value);
                }
                defineVariable(name, value);
            }
            case Term.FieldTerm(var base, var field) -> storeField(base, field, rhs, executed);
            default -> throw new IllegalArgumentException(
                    "left side of assignment must be variable or pointer field: " + lhsExpr);
        }
    }

    private void storeField(String base, String field, Term rhs, boolean executed) {
        if (structure.requireField(field).kind() == FieldModel.Kind.INT) {
            if (!executed) {
                throw new IllegalArgumentException(
                        "integer field store is supported only as a runtime operation: "
                                + base + "." + field);
            }
            int value = switch (rhs) {
                case Term.IntTerm(var literal) -> literal;
                case Term.FieldTerm(var sourceBase, var sourceField) -> {
                    structure.requireIntegerField(sourceField);
                    int sourceAddress = ensureVariableNonNull(sourceBase);
                    Integer source = requireLive(sourceAddress, sourceBase)
                            .scalarFields().get(sourceField);
                    if (source == null) {
                        throw new IllegalArgumentException(
                                "integer field copy requires a known source value: "
                                        + sourceBase + "." + sourceField);
                    }
                    yield source;
                }
                default -> throw new IllegalArgumentException(
                        "integer field store requires an integer value: " + base + "." + field);
            };
            storeScalarField(base, field, value);
            return;
        }
        structure.requirePointerField(field);
        writePointerField(base, field,
                requireInitialized(readPointer(rhs, false), formatTerm(rhs)), executed);
    }

    private int allocate(String variable, AllocationFamily family, boolean zeroed) {
        int address = nextAddress++;
        MemoryObject created = MemoryObject.heap(address, family, false);
        if (zeroed) {
            for (FieldModel field : structure.pointerFields()) {
                created = created.withPointerField(field.name(), new PointerValue.NullPtr());
            }
            for (FieldModel field : structure.integerFields()) {
                created = created.withScalarField(field.name(), 0);
            }
        }
        objects.put(address, created);
        return address;
    }

    private void deallocate(String variable, AllocationFamily family, String operation) {
        PointerValue val = getVariableValue(variable);
        if (val instanceof PointerValue.NullPtr) return;
        if (val instanceof PointerValue.UninitializedPtr) {
            throw PathViolationException.uninitializedPointerUse(variable);
        }
        if (val instanceof PointerValue.UnknownPtr) {
            int addr = newAddress();
            setVariable(variable, new PointerValue.KnownPtr(addr));
            val = new PointerValue.KnownPtr(addr);
        }
        int addr = ((PointerValue.KnownPtr) val).address();
        MemoryObject object = Objects.requireNonNull(objects.get(addr), "object " + addr);
        if (object.origin() == MemoryOrigin.AUTOMATIC || object.origin() == MemoryOrigin.STATIC) {
            throw new IllegalArgumentException(operation + " does not apply to the "
                    + object.origin() + " object " + addr + " referenced by " + variable);
        }
        if (object.origin() == MemoryOrigin.UNKNOWN) {
            throw new IllegalArgumentException(
                    operation + " of the object " + addr + " of unknown origin referenced by "
                            + variable + " is undetermined");
        }
        if (object.allocationFamily() == AllocationFamily.UNKNOWN) {
            throw new IllegalArgumentException(operation + " of the object " + addr
                    + " of unknown allocation family referenced by " + variable
                    + " is undetermined");
        }
        if (object.allocationFamily() != family) {
            throw new IllegalArgumentException(operation + " does not apply to the "
                    + object.allocationFamily() + " object " + addr + " referenced by " + variable);
        }
        if (object.lifetime() == LifetimeState.EXPIRED) {
            throw PathViolationException.doubleDeallocation(variable, operation);
        }
        objects.put(addr, object.expire(LifetimeEndReason.DEALLOCATED));
        provisionalAddresses.remove(addr);
    }

    private void dereference(String expr) {
        Term term = parseTerm(normalizeExpr(expr));
        if (!(term instanceof Term.FieldTerm(var base, var field))) {
            throw new IllegalArgumentException(
                    "deref expression must be a field access, for example x.key: " + expr);
        }
        structure.requireField(field);
        int addr = ensureVariableNonNull(base);
        requireLive(addr, base);
    }

    private void applyNumericConstraint(Term left, String op, Term right) {
        if (!"==".equals(op)) {
            throw new IllegalArgumentException("only numeric equality constraints are supported");
        }
        Term.FieldTerm ft = (left instanceof Term.FieldTerm f) ? f : (Term.FieldTerm) right;
        Term.IntTerm   it = (left instanceof Term.IntTerm   i) ? i : (Term.IntTerm) right;
        structure.requireIntegerField(ft.field());
        int addr = ensureVariableNonNull(ft.base());
        MemoryObject object = requireLive(addr, ft.base());
        Integer existing = object.scalarFields().get(ft.field());
        if (existing != null && !existing.equals(it.value())) {
            throw new InfeasiblePathException(
                    "conflicting numeric constraint for " + ft.base() + "." + ft.field());
        }
        objects.put(addr, object.withScalarField(ft.field(), it.value()));
        provisionalAddresses.remove(addr);
        if (!runtimeStores.contains(addr + "." + ft.field())) {
            MemoryObject entry = entryObjects.get(addr);
            if (entry != null && !entry.scalarFields().containsKey(ft.field())) {
                entryObjects.put(addr, entry.withScalarField(ft.field(), it.value()));
            }
        }
    }

    private void applyPointerEquality(Term left, Term right) {
        if (left instanceof Term.NullTerm())  { setPointerNull(right); return; }
        if (right instanceof Term.NullTerm()) { setPointerNull(left);  return; }

        if (left instanceof Term.VarTerm(var ln) && right instanceof Term.VarTerm(var rn)) {
            recordAlias(ln, rn);
            return;
        }

        PointerValue lv = readPointer(left,  false);
        PointerValue rv = readPointer(right, false);

        if (lv instanceof PointerValue.UnknownPtr && rv instanceof PointerValue.UnknownPtr) {
            var shared = new PointerValue.KnownPtr(newAddress());
            writePointer(left,  shared);
            writePointer(right, shared);
        } else if (lv instanceof PointerValue.UnknownPtr) {
            writePointer(left, rv);
        } else if (rv instanceof PointerValue.UnknownPtr) {
            writePointer(right, lv);
        } else {
            unifyValues(lv, rv);
        }
    }

    private void applyPointerInequality(Term left, Term right) {
        if (left instanceof Term.NullTerm())  { ensurePointerNonNull(right); return; }
        if (right instanceof Term.NullTerm()) { ensurePointerNonNull(left);  return; }

        if (left instanceof Term.VarTerm(var ln) && right instanceof Term.VarTerm(var rn)) {
            recordInequality(ln, rn);
            return;
        }

        PointerValue lv = readPointer(left,  false);
        PointerValue rv = readPointer(right, false);

        if (lv instanceof PointerValue.UnknownPtr) {
            if (rv instanceof PointerValue.UnknownPtr || rv instanceof PointerValue.NullPtr) {
                writePointer(left, new PointerValue.KnownPtr(newAddress()));
            } else {
                writePointer(left, new PointerValue.KnownPtr(
                        newAddressExcept(((PointerValue.KnownPtr) rv).address())));
            }
        } else if (rv instanceof PointerValue.UnknownPtr) {
            if (lv instanceof PointerValue.NullPtr) {
                writePointer(right, new PointerValue.KnownPtr(newAddress()));
            } else {
                writePointer(right, new PointerValue.KnownPtr(
                        newAddressExcept(((PointerValue.KnownPtr) lv).address())));
            }
        } else if (lv.equals(rv)) {
            throw InfeasiblePathException.pointerInequalityConflict();
        }
    }

    private void recordAlias(String left, String right) {
        if (left.equals(right)) return;
        if (inequalities.contains(Set.of(left, right))) {
            throw InfeasiblePathException.pointerEqualityConflict();
        }
        Set<String> combined = new HashSet<>(aliasGroup(left));
        combined.addAll(aliasGroup(right));

        Set<PointerValue> known = knownValuesFor(combined);
        if (known.size() > 1) unifyValues(known);

        aliases.add(new String[]{left, right});
        known = knownValuesFor(combined);
        if (!known.isEmpty()) setAliasGroupValue(combined, known.iterator().next());
        checkInequalities();
    }

    private void unifyValues(Collection<PointerValue> values) {
        PointerValue unified = null;
        for (PointerValue value : values) {
            unified = unified == null ? value : unifyValues(unified, value);
        }
    }

    private PointerValue unifyValues(PointerValue first, PointerValue second) {
        if (first.equals(second)) return first;
        if (first instanceof PointerValue.KnownPtr firstAddress
                && second instanceof PointerValue.KnownPtr secondAddress) {
            return new PointerValue.KnownPtr(
                    unifyAddresses(firstAddress.address(), secondAddress.address()));
        }
        throw InfeasiblePathException.pointerEqualityConflict();
    }

    private int unifyAddresses(int first, int second) {
        if (first == second) return first;
        boolean firstLoose = provisionalAddresses.contains(first);
        boolean secondLoose = provisionalAddresses.contains(second);
        if (!firstLoose && !secondLoose) {
            if (hasContradictingFields(first, second)) {
                throw InfeasiblePathException.pointerEqualityConflict();
            }
            throw new UnsupportedMergeException(first, second);
        }
        int keep = firstLoose && secondLoose ? Math.min(first, second)
                : firstLoose ? second : first;
        int drop = keep == first ? second : first;
        for (MemoryObject object : objects.values()) {
            if (object.pointerFields().containsValue(new PointerValue.KnownPtr(drop))) {
                throw new IllegalStateException(
                        "provisional object is referenced from a field: " + drop);
            }
        }
        objects.remove(drop);
        entryObjects.remove(drop);
        provisionalAddresses.remove(drop);
        PointerValue replacement = new PointerValue.KnownPtr(keep);
        if (entryPointer instanceof PointerValue.KnownPtr known && known.address() == drop) {
            entryPointer = replacement;
        }
        env.replaceAll((name, value) ->
                value instanceof PointerValue.KnownPtr known && known.address() == drop
                        ? replacement : value);
        return keep;
    }

    private boolean hasContradictingFields(int first, int second) {
        MemoryObject firstObject = objects.get(first);
        MemoryObject secondObject = objects.get(second);
        for (var scalar : firstObject.scalarFields().entrySet()) {
            Integer other = secondObject.scalarFields().get(scalar.getKey());
            if (other != null && !other.equals(scalar.getValue())) return true;
        }
        for (var pointer : firstObject.pointerFields().entrySet()) {
            PointerValue other = secondObject.pointerFields().get(pointer.getKey());
            if (other != null && isNullVersusObject(pointer.getValue(), other)) return true;
        }
        return false;
    }

    private static boolean isNullVersusObject(PointerValue first, PointerValue second) {
        return (first instanceof PointerValue.NullPtr) != (second instanceof PointerValue.NullPtr);
    }

    private void recordInequality(String left, String right) {
        if (left.equals(right) || !Collections.disjoint(aliasGroup(left), aliasGroup(right))) {
            throw InfeasiblePathException.pointerInequalityConflict();
        }
        inequalities.add(new HashSet<>(Set.of(left, right)));
        checkInequality(left, right);
    }

    private void setPointerNull(Term term) {
        writePointer(term, new PointerValue.NullPtr());
    }

    private PointerValue ensurePointerNonNull(Term term) {
        PointerValue cur = readPointer(term, false);
        if (cur instanceof PointerValue.NullPtr) {
            throw InfeasiblePathException.nullabilityConflict(formatTerm(term));
        }
        if (cur instanceof PointerValue.UnknownPtr) {
            var addr = new PointerValue.KnownPtr(newAddress());
            writePointer(term, addr);
            return addr;
        }
        return cur;
    }

    private PointerValue readPointer(Term term, boolean createMissingField) {
        return switch (term) {
            case Term.NullTerm()           -> new PointerValue.NullPtr();
            case Term.VarTerm(var name)    -> getVariableValue(name);
            case Term.FieldTerm(var base, var field) -> {
                structure.requirePointerField(field);
                int baseAddr = ensureVariableNonNull(base);
                MemoryObject baseObject = requireLive(baseAddr, base);
                PointerValue existing = baseObject.pointerFields().get(field);
                if (existing != null) yield existing;
                if (!createMissingField) yield new PointerValue.UnknownPtr();
                yield storePointerField(baseAddr, baseObject, field,
                        new PointerValue.KnownPtr(newAddress()), false);
            }
            case Term.IntTerm(var v) ->
                throw new IllegalArgumentException("integer term cannot be used as a pointer");
        };
    }

    private void requireInScope(Term term) {
        String variable = switch (term) {
            case Term.VarTerm(var name) -> name;
            case Term.FieldTerm(var base, var field) -> base;
            default -> null;
        };
        if (variable != null) requireInScope(variable);
    }

    private void requireInitialized(Term term) {
        String variable = switch (term) {
            case Term.VarTerm(var name) -> name;
            case Term.FieldTerm(var base, var field) -> base;
            default -> null;
        };
        if (variable != null && env.get(variable) instanceof PointerValue.UninitializedPtr) {
            throw PathViolationException.uninitializedPointerUse(variable);
        }
    }

    private static PointerValue requireInitialized(PointerValue value, String expression) {
        if (value instanceof PointerValue.UninitializedPtr) {
            throw PathViolationException.uninitializedPointerUse(expression);
        }
        return value;
    }

    private void requireInitializedFields(Term... terms) {
        for (Term term : terms) {
            if (term instanceof Term.FieldTerm(var base, var field)
                    && structure.requireField(field).kind() == FieldModel.Kind.POINTER
                    && env.get(base) instanceof PointerValue.KnownPtr known) {
                MemoryObject object = objects.get(known.address());
                if (object != null
                        && object.pointerFields().get(field) instanceof PointerValue.UninitializedPtr) {
                    throw PathViolationException.uninitializedPointerUse(base + "." + field);
                }
            }
        }
    }

    private void writePointer(Term term, PointerValue value) {
        switch (term) {
            case Term.VarTerm(var name)              -> setVariable(name, value);
            case Term.FieldTerm(var base, var field) -> writePointerField(base, field, value);
            default -> throw new IllegalArgumentException(
                    "cannot assign pointer value to " + formatTerm(term));
        }
    }

    private void writePointerField(String base, String field, PointerValue value) {
        writePointerField(base, field, value, false);
    }

    private void writePointerField(
            String base, String field, PointerValue value, boolean executed) {
        structure.requirePointerField(field);
        PointerValue resolved = (value instanceof PointerValue.UnknownPtr)
                ? new PointerValue.KnownPtr(newAddress()) : value;
        int baseAddr = ensureVariableNonNull(base);
        MemoryObject baseObject = requireLive(baseAddr, base);
        if (!executed) {
            PointerValue existing = baseObject.pointerFields().get(field);
            if (existing != null
                    && !(existing instanceof PointerValue.UnknownPtr)
                    && !(existing instanceof PointerValue.UninitializedPtr)
                    && !existing.equals(resolved)) {
                throw new InfeasiblePathException(base + "." + field + " has conflicting pointer values");
            }
        }
        storePointerField(baseAddr, baseObject, field, resolved, executed);
    }

    private void storeScalarField(String base, String field, int value) {
        int baseAddr = ensureVariableNonNull(base);
        MemoryObject baseObject = requireLive(baseAddr, base);
        objects.put(baseAddr, baseObject.withScalarField(field, value));
        provisionalAddresses.remove(baseAddr);
        runtimeStores.add(baseAddr + "." + field);
    }

    private PointerValue storePointerField(
            int baseAddress, MemoryObject base, String field, PointerValue value, boolean executed) {
        objects.put(baseAddress, base.withPointerField(field, value));
        provisionalAddresses.remove(baseAddress);
        if (value instanceof PointerValue.KnownPtr known) {
            provisionalAddresses.remove(known.address());
        }
        String key = baseAddress + "." + field;
        if (executed) {
            runtimeStores.add(key);
        } else if (!runtimeStores.contains(key)) {
            MemoryObject entry = entryObjects.get(baseAddress);
            if (entry != null && !entry.pointerFields().containsKey(field)) {
                if (value instanceof PointerValue.KnownPtr known
                        && !entryObjects.containsKey(known.address())) {
                    throw new IllegalArgumentException("input structure object " + baseAddress
                            + " cannot reference the runtime object " + known.address()
                            + " in its entry state");
                }
                entryObjects.put(baseAddress, entry.withPointerField(field, value));
            }
        }
        return value;
    }

    private void setVariable(String variable, PointerValue value) {
        requireInScope(variable);
        PointerValue resolved = (value instanceof PointerValue.UnknownPtr)
                ? new PointerValue.KnownPtr(newAddress()) : value;
        Set<String>   group  = aliasGroup(variable);
        Set<PointerValue> known = knownValuesFor(group);
        if (known.isEmpty()) {
            setAliasGroupValue(group, resolved);
        } else {
            List<PointerValue> values = new ArrayList<>(known);
            values.add(resolved);
            unifyValues(values);
            setAliasGroupValue(group, knownValuesFor(group).iterator().next());
        }
        checkInequalities();
    }

    private void defineVariable(String variable, PointerValue value) {
        requireInScope(variable);
        detach(variable);
        env.put(variable, value);
        obscureEntryPointer(variable);
    }

    private void detach(String variable) {
        List<String> remaining = new ArrayList<>(new TreeSet<>(aliasGroup(variable)));
        remaining.remove(variable);
        aliases.removeIf(pair -> pair[0].equals(variable) || pair[1].equals(variable));
        inequalities.removeIf(pair -> pair.contains(variable));
        for (int i = 0; i < remaining.size(); i++) {
            for (int j = i + 1; j < remaining.size(); j++) {
                String first = remaining.get(i);
                String second = remaining.get(j);
                boolean present = aliases.stream().anyMatch(pair ->
                        (pair[0].equals(first) && pair[1].equals(second))
                                || (pair[0].equals(second) && pair[1].equals(first)));
                if (!present) aliases.add(new String[]{first, second});
            }
        }
    }

    private void setAliasGroupValue(Set<String> group, PointerValue value) {
        for (String name : group) {
            env.put(name, value);
            recordEntryPointer(name);
        }
    }

    private PointerValue getVariableValue(String variable) {
        requireInScope(variable);
        Set<String>   group = aliasGroup(variable);
        Set<PointerValue> known = knownValuesFor(group);
        if (known.size() > 1) throw InfeasiblePathException.pointerEqualityConflict();
        if (!known.isEmpty()) return known.iterator().next();
        PointerValue own = env.get(variable);
        return own == null ? new PointerValue.UnknownPtr() : own;
    }

    private Set<PointerValue> knownValuesFor(Set<String> group) {
        Set<PointerValue> known = new HashSet<>();
        for (String name : group) {
            PointerValue value = env.get(name);
            if (value != null && !isUndetermined(value)) known.add(value);
        }
        return known;
    }

    private static boolean isUndetermined(PointerValue value) {
        return value instanceof PointerValue.UninitializedPtr
                || value instanceof PointerValue.UnknownPtr;
    }

    private int ensureVariableNonNull(String variable) {
        PointerValue val = getVariableValue(variable);
        if (val instanceof PointerValue.UninitializedPtr) {
            throw PathViolationException.uninitializedPointerUse(variable);
        }
        if (val instanceof PointerValue.NullPtr) {
            throw PathViolationException.nullDereference(variable);
        }
        if (val instanceof PointerValue.UnknownPtr) {
            int addr = newAddress();
            setVariable(variable, new PointerValue.KnownPtr(addr));
            return addr;
        }
        return ((PointerValue.KnownPtr) val).address();
    }

    private MemoryObject requireLive(int address, String variable) {
        MemoryObject object = Objects.requireNonNull(objects.get(address), "object " + address);
        if (object.lifetime() == LifetimeState.EXPIRED) {
            throw PathViolationException.useAfterLifetimeEnd(variable, object.endReason());
        }
        return object;
    }

    private int newAddress() {
        int addr = nextAddress++;
        MemoryObject created = MemoryObject.heap(addr, inputFamily, true);
        objects.put(addr, created);
        entryObjects.put(addr, created);
        provisionalAddresses.add(addr);
        return addr;
    }

    private int newAddressExcept(int forbidden) {
        int addr = newAddress();
        if (addr == forbidden) addr = newAddress();
        return addr;
    }

    private Set<String> aliasGroup(String variable) {
        Set<String> group = new HashSet<>();
        group.add(variable);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String[] pair : aliases) {
                if (group.contains(pair[0]) && group.add(pair[1])) changed = true;
                if (group.contains(pair[1]) && group.add(pair[0])) changed = true;
            }
        }
        return group;
    }

    private void checkInequalities() {
        for (Set<String> pair : inequalities) {
            var it = pair.iterator();
            checkInequality(it.next(), it.next());
        }
    }

    private void checkInequality(String left, String right) {
        if (!Collections.disjoint(aliasGroup(left), aliasGroup(right))) {
            throw InfeasiblePathException.pointerInequalityConflict();
        }
        PointerValue lv = getVariableValue(left);
        PointerValue rv = getVariableValue(right);
        if (!(lv instanceof PointerValue.UnknownPtr)
                && !(rv instanceof PointerValue.UnknownPtr)
                && lv.equals(rv)) {
            throw InfeasiblePathException.pointerInequalityConflict();
        }
    }

    private void materializeInequalityVariables() {
        Set<String> variables = new TreeSet<>();
        for (Set<String> pair : inequalities) variables.addAll(pair);

        for (String variable : variables) {
            if (getVariableValue(variable) instanceof PointerValue.UnknownPtr) {
                setVariable(variable, new PointerValue.KnownPtr(newAddress()));
            }
        }
        checkInequalities();
    }

    private static boolean isNumericConstraint(Term left, Term right) {
        return (left instanceof Term.FieldTerm && right instanceof Term.IntTerm)
                || (left instanceof Term.IntTerm && right instanceof Term.FieldTerm);
    }

    private static String normalizeExpr(String expr) {
        return expr.replace("->", ".").trim().replaceAll("\\s+", " ");
    }

    private static Term parseTerm(String expr) {
        expr = expr.strip();
        if ("NULL".equals(expr))           return new Term.NullTerm();
        if (INT_RE.matcher(expr).matches()) return new Term.IntTerm(Integer.parseInt(expr));
        var fm = FIELD_RE.matcher(expr);
        if (fm.matches()) return new Term.FieldTerm(fm.group("base"), fm.group("field"));
        if (NAME_RE.matcher(expr).matches()) return new Term.VarTerm(expr);
        throw new IllegalArgumentException("unsupported expression term: " + expr);
    }

    private static String formatTerm(Term term) {
        return switch (term) {
            case Term.NullTerm()           -> "NULL";
            case Term.IntTerm(var v)       -> String.valueOf(v);
            case Term.VarTerm(var n)       -> n;
            case Term.FieldTerm(var b, var f) -> b + "." + f;
        };
    }

    private static final class Scope {
        private final Set<Integer> automaticObjects = new LinkedHashSet<>();
        private final Set<String> declarations = new LinkedHashSet<>();
    }

    private MappingResult buildResult() {
        materializeInequalityVariables();
        return new MappingResult(
                objects, entryObjects, env, constraints,
                targetFunction, rootVariable, structure,
                resultStatus, violationKind, diagnostic, terminalOperationIndex,
                entryPointerRecorded ? entryPointer : null);
    }
}
