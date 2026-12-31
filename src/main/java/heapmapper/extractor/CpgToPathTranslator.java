package heapmapper.extractor;

import heapmapper.cpg.CpgExpression;
import heapmapper.cpg.CpgNode;
import heapmapper.cpg.DeclarationFacts;
import heapmapper.cpg.SourceLocation;
import heapmapper.model.FieldModel;
import heapmapper.model.MemoryOrigin;
import heapmapper.model.PathDocument;
import heapmapper.model.PathOperation;
import heapmapper.model.PointerValue;
import heapmapper.model.StructureModel;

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

import static heapmapper.extractor.UnsupportedCpgTranslationException.Reason;

/** Translates an extracted CPG path to the existing phase-aware backend IR. */
public final class CpgToPathTranslator {

    private static final Pattern C_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    public ExtractedPath translate(
            ExtractedCpgPath path,
            StructureModel structure,
            String entryPointerSymbolId) {
        return translate(path, structure, entryPointerSymbolId, DeclarationFacts.NONE);
    }

    public ExtractedPath translate(
            ExtractedCpgPath path,
            StructureModel structure,
            String entryPointerSymbolId,
            DeclarationFacts facts) {
        Objects.requireNonNull(path, "extracted CPG path");
        Objects.requireNonNull(structure, "structure model");
        Objects.requireNonNull(entryPointerSymbolId, "entry pointer symbol id");
        Objects.requireNonNull(facts, "declaration facts");

        Context context = buildContext(path, structure, entryPointerSymbolId);
        validatePath(path, context);

        var operations = new ArrayList<PathOperation>(path.elements().size());
        var provenance = new ArrayList<OperationProvenance>(path.elements().size());
        List<DeclarationFacts.Block> blocks = blocks(path, facts);
        var openBlocks = new ArrayDeque<DeclarationFacts.Block>();
        for (CpgPathElement element : path.elements()) {
            if (phase(element, context) != OperationPhase.INITIAL_STATE_CONSTRAINT
                    || !context.objectsBefore().getOrDefault(element.nodeId(), List.of()).isEmpty()) {
                while (!openBlocks.isEmpty() && follows(element, openBlocks.peek())) {
                    DeclarationFacts.Block left = openBlocks.pop();
                    operations.add(new PathOperation.LeaveScope());
                    provenance.add(toScopeProvenance(operations.size() - 1, element,
                            "exit of the block that ends at line " + left.endLine()
                                    + " before " + element.nodeId()));
                }
                for (DeclarationFacts.Block block : blocks) {
                    if (!openBlocks.contains(block) && contains(block, element)) {
                        openBlocks.push(block);
                        operations.add(new PathOperation.EnterScope());
                        provenance.add(toScopeProvenance(operations.size() - 1, element,
                                "entry into the block that starts at line " + block.startLine()
                                        + " before " + element.nodeId()));
                    }
                }
            }
            for (CpgNode.Symbol object : context.objectsBefore()
                    .getOrDefault(element.nodeId(), List.of())) {
                int objectIndex = operations.size();
                operations.add(new PathOperation.AddrOf(object.name(),
                        objectOrigin(context.objects().get(object.id()))));
                provenance.add(toObjectProvenance(objectIndex, element, object));
            }
            for (CpgNode.Symbol local : context.declarationsBefore()
                    .getOrDefault(element.nodeId(), List.of())) {
                DeclaredState state = declarationState(local, element, context);
                int declarationIndex = operations.size();
                operations.add(new PathOperation.Declare(local.name(), state.initial()));
                provenance.add(toDeclarationProvenance(
                        declarationIndex, element, local, state));
            }
            PathOperation operation = translateElement(element, context);
            int index = operations.size();
            operations.add(operation);
            provenance.add(toProvenance(index, element, operation, context));
        }

        var document = new PathDocument(
                structure,
                context.entryPointer().name(),
                path.target().function(),
                operations);
        return new ExtractedPath(document, provenance);
    }

    private static Context buildContext(
            ExtractedCpgPath path,
            StructureModel structure,
            String entryPointerSymbolId) {
        var symbols = new LinkedHashMap<String, CpgNode.Symbol>();
        var names = new HashMap<String, String>();
        var declarations = new HashMap<String, String>();
        var definitions = new LinkedHashMap<String, List<CpgPathElement>>();
        var elementsById = new LinkedHashMap<String, CpgPathElement>();
        var firstMentions = new LinkedHashMap<String, FirstMention>();

        for (CpgPathElement element : path.elements()) {
            if (elementsById.putIfAbsent(element.nodeId(), element) != null) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "duplicate path element " + element.nodeId());
            }
            for (CpgNode.Symbol symbol : concat(element.definitions(), element.uses())) {
                requireIdentifier(symbol, element);
                CpgNode.Symbol previous = symbols.putIfAbsent(symbol.id(), symbol);
                if (previous != null && !previous.equals(symbol)) {
                    throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                            "conflicting metadata for symbol " + symbol.id());
                }
                String previousId = names.putIfAbsent(symbol.name(), symbol.id());
                if (previousId != null && !previousId.equals(symbol.id())) {
                    throw unsupported(Reason.UNRESOLVED_ALIAS, element,
                            "distinct CPG symbols share backend name '" + symbol.name() + "'");
                }
                String declarationSymbol = declarations.putIfAbsent(
                        symbol.declarationId(), symbol.id());
                if (declarationSymbol != null && !declarationSymbol.equals(symbol.id())) {
                    throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                            "declaration " + symbol.declarationId()
                                    + " has multiple symbol identities");
                }
                firstMentions.putIfAbsent(symbol.id(), new FirstMention(element, symbol,
                        element.definitions().contains(symbol)
                                && !element.uses().contains(symbol)));
            }
            for (CpgNode.Symbol definition : element.definitions()) {
                definitions.computeIfAbsent(definition.id(), ignored -> new ArrayList<>())
                        .add(element);
            }
        }

        CpgNode.Symbol entryPointer = symbols.get(entryPointerSymbolId);
        if (entryPointer == null) {
            throw unsupported(Reason.UNRESOLVED_SYMBOL, path.targetNode(),
                    "entry pointer symbol is absent from extracted path: "
                            + entryPointerSymbolId);
        }
        requirePointerDepth(entryPointer, path.targetNode());
        if (definitions.containsKey(entryPointer.id())) {
            throw unsupported(Reason.UNRESOLVED_SYMBOL, path.targetNode(),
                    "entry pointer is defined inside the target path: " + entryPointer.id());
        }
        List<CpgNode.Symbol> undefinedPointers = symbols.values().stream()
                .filter(symbol -> symbol.pointerDepth() > 0)
                .filter(symbol -> !definitions.containsKey(symbol.id()))
                .filter(symbol -> !symbol.id().equals(entryPointer.id()))
                .toList();
        List<CpgNode.Symbol> unassignedLocals = undefinedPointers.stream()
                .filter(symbol -> path.declarations().containsKey(symbol.id()))
                .filter(symbol -> !startsUninitialized(symbol, path))
                .toList();
        if (!unassignedLocals.isEmpty()) {
            CpgNode.Symbol symbol = unassignedLocals.getFirst();
            throw unsupported(Reason.UNDETERMINED_DECLARATION_STATE,
                    firstMentions.get(symbol.id()).element(),
                    undeterminedMessage(symbol, path));
        }
        List<CpgNode.Symbol> otherUndefinedPointers = undefinedPointers.stream()
                .filter(symbol -> !path.declarations().containsKey(symbol.id()))
                .toList();
        if (!otherUndefinedPointers.isEmpty()) {
            throw unsupported(Reason.UNRESOLVED_ALIAS, path.targetNode(),
                    "path references additional undefined pointer symbol '"
                            + otherUndefinedPointers.getFirst().name() + "' ("
                            + otherUndefinedPointers.getFirst().id() + ")");
        }
        Map<String, ExtractedCpgPath.Declaration> objects = localObjects(symbols, entryPointer, path);
        return new Context(
                structure,
                Map.copyOf(symbols),
                copyDefinitions(definitions),
                Map.copyOf(elementsById),
                entryPointer,
                entryPointer.typeId(),
                localDeclarations(firstMentions, definitions, entryPointer, path),
                objects,
                objectsBefore(firstMentions, objects),
                mentions(elementsById),
                path);
    }

    private static Map<String, ExtractedCpgPath.Declaration> localObjects(
            Map<String, CpgNode.Symbol> symbols,
            CpgNode.Symbol entryPointer,
            ExtractedCpgPath path) {
        var objects = new LinkedHashMap<String, ExtractedCpgPath.Declaration>();
        symbols.values().stream()
                .filter(symbol -> symbol.pointerDepth() == 0)
                .filter(symbol -> symbol.typeId().equals(entryPointer.typeId()))
                .filter(symbol -> path.declarations().containsKey(symbol.id()))
                .forEach(symbol -> objects.put(symbol.id(),
                        path.declarations().get(symbol.id())));
        return Map.copyOf(objects);
    }

    private static Map<String, List<CpgNode.Symbol>> objectsBefore(
            Map<String, FirstMention> firstMentions,
            Map<String, ExtractedCpgPath.Declaration> objects) {
        var before = new LinkedHashMap<String, List<CpgNode.Symbol>>();
        firstMentions.values().stream()
                .filter(mention -> objects.containsKey(mention.symbol().id()))
                .forEach(mention -> before
                        .computeIfAbsent(mention.element().nodeId(), ignored -> new ArrayList<>())
                        .add(mention.symbol()));
        var copy = new LinkedHashMap<String, List<CpgNode.Symbol>>();
        before.forEach((key, value) -> copy.put(key, List.copyOf(value)));
        return Map.copyOf(copy);
    }

    private static List<DeclarationFacts.Block> blocks(
            ExtractedCpgPath path,
            DeclarationFacts facts) {
        if (!facts.available()) return List.of();
        String function = path.target().function();
        return facts.blocks().stream()
                .filter(DeclarationFacts.Block::located)
                .filter(block -> block.function().equals(function))
                .sorted(Comparator.comparing(DeclarationFacts.Block::startLine)
                        .thenComparing(DeclarationFacts.Block::startColumn))
                .toList();
    }

    private static boolean follows(
            CpgPathElement element,
            DeclarationFacts.Block block) {
        SourceLocation location = element.provenance().location();
        if (location.line() != block.endLine()) return location.line() > block.endLine();
        return column(location) > block.endColumn();
    }

    private static boolean contains(DeclarationFacts.Block block, CpgPathElement element) {
        SourceLocation location = element.provenance().location();
        if (follows(element, block)) return false;
        if (location.line() != block.startLine()) return location.line() > block.startLine();
        return column(location) >= block.startColumn();
    }

    private static int column(SourceLocation location) {
        return location.column() == null ? 1 : location.column();
    }

    private static OperationProvenance toScopeProvenance(
            int index,
            CpgPathElement element,
            String explanation) {
        CpgPathProvenance source = element.provenance();
        return new OperationProvenance(
                index,
                OperationPhase.RUNTIME_PATH_OPERATION,
                source.location(),
                source.function(),
                source.cpgNodeIds(),
                source.diagnosticCode(),
                explanation);
    }

    private static MemoryOrigin objectOrigin(ExtractedCpgPath.Declaration declaration) {
        return switch (declaration.storage()) {
            case AUTOMATIC -> MemoryOrigin.AUTOMATIC;
            case STATIC -> MemoryOrigin.STATIC;
            case UNKNOWN -> MemoryOrigin.UNKNOWN;
        };
    }

    private static Map<String, List<CpgPathElement>> mentions(
            Map<String, CpgPathElement> elementsById) {
        var mentions = new LinkedHashMap<String, List<CpgPathElement>>();
        elementsById.values().forEach(element -> concat(element.definitions(), element.uses())
                .forEach(symbol -> mentions
                        .computeIfAbsent(symbol.id(), ignored -> new ArrayList<>())
                        .add(element)));
        var copy = new LinkedHashMap<String, List<CpgPathElement>>();
        mentions.forEach((key, value) -> copy.put(key, List.copyOf(value)));
        return Map.copyOf(copy);
    }

    private static Map<String, List<CpgNode.Symbol>> localDeclarations(
            Map<String, FirstMention> firstMentions,
            Map<String, List<CpgPathElement>> definitions,
            CpgNode.Symbol entryPointer,
            ExtractedCpgPath path) {
        var declarations = new LinkedHashMap<String, List<CpgNode.Symbol>>();
        for (FirstMention mention : firstMentions.values()) {
            CpgNode.Symbol symbol = mention.symbol();
            if (symbol.id().equals(entryPointer.id()) || symbol.pointerDepth() == 0) {
                continue;
            }
            boolean uninitializedAtDeclaration = startsUninitialized(symbol, path);
            if (!definitions.containsKey(symbol.id()) && !uninitializedAtDeclaration) {
                continue;
            }
            if (!mention.definition() && !uninitializedAtDeclaration) {
                throw unsupported(Reason.UNDETERMINED_DECLARATION_STATE, mention.element(),
                        "pointer '" + symbol.name() + "' is used before its first definition,"
                                + " so its declaration state is undetermined");
            }
            declarations.computeIfAbsent(mention.element().nodeId(), ignored -> new ArrayList<>())
                    .add(symbol);
        }
        var copy = new LinkedHashMap<String, List<CpgNode.Symbol>>();
        declarations.forEach((key, value) -> copy.put(key, List.copyOf(value)));
        return Map.copyOf(copy);
    }

    private record DeclaredState(PointerValue initial, boolean initializer, String note) {

        private DeclaredState(PointerValue initial, boolean initializer) {
            this(initial, initializer, null);
        }
    }

    private static final String UNINITIALIZED_BY_DECLARATION =
            ", uninitialized at its declaration: automatic storage, no initializer, no address-of"
                    + " operator for it in the translation unit";

    private static DeclaredState declarationState(
            CpgNode.Symbol symbol,
            CpgPathElement element,
            Context context) {
        ExtractedCpgPath.Declaration declaration = context.path().declarations().get(symbol.id());
        if (declaration == null) {
            throw unsupported(Reason.UNDETERMINED_DECLARATION_STATE, element,
                    "declaration of pointer '" + symbol.name()
                            + "' is not in the slice, so its state is undetermined");
        }
        SourceLocation definition = element.provenance().location();
        CpgNode.Symbol defined = element.definitions().stream()
                .filter(candidate -> candidate.id().equals(symbol.id()))
                .findFirst()
                .orElse(null);
        if (defined == null && declaration.startsUninitialized()) {
            return new DeclaredState(new PointerValue.UninitializedPtr(), false,
                    UNINITIALIZED_BY_DECLARATION);
        }
        if (!ExtractedCpgPath.Declaration.located(defined, definition)) {
            throw unsupported(Reason.UNDETERMINED_DECLARATION_STATE, element,
                    "the slice does not locate the assignment to pointer '" + symbol.name()
                            + "', so it is undetermined whether the assignment initializes it");
        }
        boolean initializer = ExtractedCpgPath.Declaration.initializes(defined, definition);
        boolean nullInitializer = initializer && nullInitializer(element);
        if (declaration.storage() == ExtractedCpgPath.Declaration.Storage.STATIC) {
            if (initializer) {
                requireAssignmentBeforeRead(symbol, element, context,
                        "pointer '" + symbol.name() + "' is a static local and is read before a"
                                + " statement assignment on the path; its initializer does not"
                                + " run on every call, and its value may come from an earlier"
                                + " call, which is not modelled");
            }
            return new DeclaredState(new PointerValue.UnknownPtr(), initializer);
        }
        if (nullInitializer && declaration.storage() == ExtractedCpgPath.Declaration.Storage.UNKNOWN) {
            requireAssignmentBeforeRead(symbol, element, context,
                    "pointer '" + symbol.name() + "' is initialized with NULL at its declaration"
                            + " and read before any assignment on the path; the slice does not"
                            + " show whether it has static storage, in which case the"
                            + " initializer does not run on every call");
        }
        if (initializer) {
            return new DeclaredState(nullInitializer
                    ? new PointerValue.NullPtr()
                    : new PointerValue.UnknownPtr(), true);
        }
        return new DeclaredState(declaration.initialized()
                ? new PointerValue.UnknownPtr()
                : new PointerValue.UninitializedPtr(), false);
    }

    private static boolean startsUninitialized(CpgNode.Symbol symbol, ExtractedCpgPath path) {
        ExtractedCpgPath.Declaration declaration = path.declarations().get(symbol.id());
        return declaration != null && declaration.startsUninitialized();
    }

    private static String undeterminedMessage(CpgNode.Symbol symbol, ExtractedCpgPath path) {
        ExtractedCpgPath.Declaration declaration = Objects.requireNonNull(
                path.declarations().get(symbol.id()), "declaration of " + symbol.id());
        String pointer = "pointer '" + symbol.name() + "'";
        if (declaration.storage() == ExtractedCpgPath.Declaration.Storage.STATIC) {
            return pointer + " is a static local and is read without any assignment on the path;"
                    + " its value may come from an earlier call, which is not modelled";
        }
        if (declaration.storage() != ExtractedCpgPath.Declaration.Storage.UNKNOWN
                && declaration.addressTaken()) {
            return pointer + " is read without any assignment on the path and its address is taken"
                    + " in the function, so it may be assigned through that address; the slice does"
                    + " not show such writes and its value is undetermined";
        }
        return pointer + " is read without any assignment on the path; the slice does not show"
                + " whether it is initialized, so its value is undetermined";
    }

    private static void requireAssignmentBeforeRead(
            CpgNode.Symbol symbol,
            CpgPathElement definition,
            Context context,
            String message) {
        List<CpgPathElement> mentions = context.mentions().getOrDefault(symbol.id(), List.of());
        int index = mentions.indexOf(definition);
        if (index < 0 || index + 1 >= mentions.size()) return;
        CpgPathElement next = mentions.get(index + 1);
        if (next.uses().contains(symbol)) {
            throw unsupported(Reason.UNDETERMINED_DECLARATION_STATE, next, message);
        }
    }

    private static boolean nullInitializer(CpgPathElement element) {
        if (!(element.expression() instanceof CpgExpression.Binary binary)
                || binary.operator() != CpgExpression.BinaryOperator.ASSIGN) {
            return false;
        }
        return switch (binary.right()) {
            case CpgExpression.NullLiteral ignored -> true;
            case CpgExpression.IntegerLiteral literal -> literal.value() == 0;
            default -> false;
        };
    }

    private static void validatePath(ExtractedCpgPath path, Context context) {
        validateDependencyMetadata(path, context);
        Set<String> targetControllers = Set.copyOf(
                path.targetNode().controllingPredicateIds());
        var seen = new HashSet<String>();
        for (CpgPathElement element : path.elements()) {
            for (String dependencyId : element.dataDependencyIds()) {
                if (!seen.contains(dependencyId)) {
                    throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                            "data dependency is not an earlier path element: " + dependencyId);
                }
            }
            for (String controllerId : element.controllingPredicateIds()) {
                if (!seen.contains(controllerId)) {
                    throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                            "controlling predicate is not an earlier path element: "
                                    + controllerId);
                }
            }
            if (element.kind() == CpgPathElement.Kind.CONTROL_PREDICATE
                    && !targetControllers.contains(element.nodeId())) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "predicate does not control target reachability");
            }
            validateElementMetadata(element, context);
            validateSymbolDependencies(element, context, seen);
            validateFieldDependencies(element, context, seen);
            seen.add(element.nodeId());
        }
    }

    private static void validateDependencyMetadata(ExtractedCpgPath path, Context context) {
        if (Set.copyOf(path.dataDependencies()).size() != path.dataDependencies().size()
                || Set.copyOf(path.controlDependencies()).size()
                        != path.controlDependencies().size()) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, path.targetNode(),
                    "authoritative dependency lists contain duplicate edges");
        }
        for (ExtractedCpgPath.DataDependency dependency : path.dataDependencies()) {
            CpgPathElement producer = context.elementsById().get(dependency.producerId());
            CpgPathElement consumer = context.elementsById().get(dependency.consumerId());
            if (producer == null || consumer == null
                    || !consumer.dataDependencyIds().contains(producer.nodeId())
                    || !produces(producer, dependency.symbolId())
                    || !consumes(consumer, dependency.symbolId())) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA,
                        consumer != null ? consumer : path.targetNode(),
                        "invalid authoritative data dependency "
                                + dependency.producerId() + " -> "
                                + dependency.consumerId() + " for "
                                + dependency.symbolId());
            }
        }
        for (CpgPathElement element : path.elements()) {
            for (String producerId : element.dataDependencyIds()) {
                boolean declared = path.dataDependencies().stream().anyMatch(dependency ->
                        dependency.producerId().equals(producerId)
                                && dependency.consumerId().equals(element.nodeId()));
                if (!declared) {
                    throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                            "element dependency is absent from authoritative data edges: "
                                    + producerId);
                }
            }
            var expectedControllers = new LinkedHashSet<String>();
            collectControllers(element.nodeId(), path.controlDependencies(),
                    expectedControllers, new HashSet<>(), element);
            if (element.controllingPredicateIds().size()
                            != Set.copyOf(element.controllingPredicateIds()).size()
                    || !Set.copyOf(element.controllingPredicateIds())
                            .equals(expectedControllers)) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "controlling predicates differ from authoritative control edges");
            }
        }
        for (ExtractedCpgPath.ControlDependency dependency : path.controlDependencies()) {
            CpgPathElement predicate = context.elementsById().get(dependency.predicateId());
            CpgPathElement controlled = context.elementsById().get(dependency.controlledId());
            if (predicate == null || controlled == null
                    || predicate.kind() != CpgPathElement.Kind.CONTROL_PREDICATE
                    || predicate.branchPolarity() != dependency.requiredBranch()
                    || !controlled.controllingPredicateIds().contains(predicate.nodeId())) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA,
                        controlled != null ? controlled : path.targetNode(),
                        "invalid authoritative control dependency "
                                + dependency.predicateId() + " -> "
                                + dependency.controlledId());
            }
        }
    }

    private static void collectControllers(
            String controlledId,
            List<ExtractedCpgPath.ControlDependency> dependencies,
            Set<String> result,
            Set<String> visiting,
            CpgPathElement owner) {
        if (!visiting.add(controlledId)) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, owner,
                    "cyclic authoritative control dependencies");
        }
        for (ExtractedCpgPath.ControlDependency dependency : dependencies) {
            if (!dependency.controlledId().equals(controlledId)) continue;
            if (result.add(dependency.predicateId())) {
                collectControllers(dependency.predicateId(), dependencies, result, visiting,
                        owner);
            }
        }
        visiting.remove(controlledId);
    }

    private static boolean produces(CpgPathElement element, String symbolId) {
        return element.definitions().stream().anyMatch(symbol -> symbol.id().equals(symbolId))
                || element.fieldAccesses().stream().anyMatch(access ->
                        access.access() == CpgNode.AccessKind.WRITE
                                && access.baseSymbolId().equals(symbolId));
    }

    private static boolean consumes(CpgPathElement element, String symbolId) {
        return element.uses().stream().anyMatch(symbol -> symbol.id().equals(symbolId))
                || element.fieldAccesses().stream()
                        .anyMatch(access -> access.baseSymbolId().equals(symbolId));
    }

    private static void validateElementMetadata(CpgPathElement element, Context context) {
        CpgPathProvenance provenance = element.provenance();
        if (!provenance.function().equals(context.path().target().function())
                || !provenance.cpgNodeIds().contains(element.nodeId())) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "provenance does not identify the path element in the target function");
        }
        if (element == context.path().targetNode()
                && !provenance.location().equals(context.path().target().location())) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "target provenance location differs from requested target");
        }
        if (element.kind() != CpgPathElement.Kind.CONTROL_PREDICATE
                && element.kind() != CpgPathElement.Kind.TARGET
                && element.category() != CpgPathElement.Category.RUNTIME_EVENT) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "non-predicate path operation must be a runtime event");
        }

        boolean callKind = element.kind() == CpgPathElement.Kind.ALLOCATION
                || element.kind() == CpgPathElement.Kind.DEALLOCATION
                || element.kind() == CpgPathElement.Kind.CALL;
        if (callKind && element.expression() != null) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "call element carries an additional expression");
        }
        if (!callKind && element.kind() != CpgPathElement.Kind.TARGET
                && element.call() != null) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "non-call element carries hidden call semantics");
        }
        if (element.kind() == CpgPathElement.Kind.TARGET
                && (element.expression() == null) == (element.call() == null)) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "target must carry exactly one expression or call");
        }

        Set<String> expectedUses = expressionUses(element.expression());
        if (element.call() != null) {
            expectedUses.addAll(element.call().argumentSymbolIds());
        }
        Set<String> actualUses = symbolIds(element.uses());
        if (actualUses.size() != element.uses().size() || !actualUses.equals(expectedUses)) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "element uses do not exactly describe its expression and call");
        }

        List<CpgNode.FieldAccess> expectedAccesses = expressionFieldAccesses(
                element.expression());
        if (Set.copyOf(element.fieldAccesses()).size() != element.fieldAccesses().size()
                || Set.copyOf(expectedAccesses).size() != expectedAccesses.size()
                || !Set.copyOf(element.fieldAccesses()).equals(Set.copyOf(expectedAccesses))) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "field access metadata does not exactly describe the expression");
        }

        if (element.kind() == CpgPathElement.Kind.POINTER_ASSIGNMENT) {
            CpgExpression.Binary assignment = requireAssignment(element);
            if (!(assignment.left() instanceof CpgExpression.SymbolRef left)
                    || element.definitions().size() != 1
                    || !element.definitions().getFirst().id().equals(left.symbolId())) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "pointer assignment definition does not match its destination");
            }
        } else if (element.kind() != CpgPathElement.Kind.SCALAR_ASSIGNMENT
                && element.kind() != CpgPathElement.Kind.ALLOCATION
                && !element.definitions().isEmpty()) {
            throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "element kind must not define symbols: " + element.kind());
        }
        if (element.kind() == CpgPathElement.Kind.DEALLOCATION) {
            CpgNode.Call call = requireCall(element);
            if (call.argumentSymbolIds().size() != 1
                    || element.uses().stream().noneMatch(symbol ->
                            symbol.id().equals(call.argumentSymbolIds().getFirst()))) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "free argument is absent from element uses");
            }
        }
    }

    private static Set<String> expressionUses(CpgExpression expression) {
        var result = new LinkedHashSet<String>();
        if (expression == null) return result;
        if (expression instanceof CpgExpression.Binary binary
                && binary.operator() == CpgExpression.BinaryOperator.ASSIGN) {
            if (binary.left() instanceof CpgExpression.FieldRef field) {
                result.add(field.baseSymbolId());
            }
            collectExpressionUses(binary.right(), result);
        } else {
            collectExpressionUses(expression, result);
        }
        return result;
    }

    private static void collectExpressionUses(
            CpgExpression expression,
            Set<String> result) {
        switch (expression) {
            case CpgExpression.SymbolRef(var symbolId) -> result.add(symbolId);
            case CpgExpression.FieldRef field -> result.add(field.baseSymbolId());
            case CpgExpression.AddressOf(var symbolId) -> result.add(symbolId);
            case CpgExpression.Binary binary -> {
                collectExpressionUses(binary.left(), result);
                collectExpressionUses(binary.right(), result);
            }
            case CpgExpression.NullLiteral ignored -> {}
            case CpgExpression.IntegerLiteral ignored -> {}
        }
    }

    private static List<CpgNode.FieldAccess> expressionFieldAccesses(
            CpgExpression expression) {
        var result = new ArrayList<CpgNode.FieldAccess>();
        if (expression == null) return result;
        if (expression instanceof CpgExpression.Binary binary
                && binary.operator() == CpgExpression.BinaryOperator.ASSIGN) {
            collectFieldAccesses(binary.left(), CpgNode.AccessKind.WRITE, result);
            collectFieldAccesses(binary.right(), CpgNode.AccessKind.READ, result);
        } else {
            collectFieldAccesses(expression, CpgNode.AccessKind.READ, result);
        }
        return result;
    }

    private static void collectFieldAccesses(
            CpgExpression expression,
            CpgNode.AccessKind access,
            List<CpgNode.FieldAccess> result) {
        switch (expression) {
            case CpgExpression.FieldRef field -> result.add(new CpgNode.FieldAccess(
                    field.baseSymbolId(), field.fieldName(), field.ownerTypeId(),
                    field.resultTypeId(), access));
            case CpgExpression.Binary binary -> {
                collectFieldAccesses(binary.left(), access, result);
                collectFieldAccesses(binary.right(), access, result);
            }
            case CpgExpression.SymbolRef ignored -> {}
            case CpgExpression.AddressOf ignored -> {}
            case CpgExpression.NullLiteral ignored -> {}
            case CpgExpression.IntegerLiteral ignored -> {}
        }
    }

    private static Set<String> symbolIds(List<CpgNode.Symbol> symbols) {
        var ids = new LinkedHashSet<String>();
        symbols.forEach(symbol -> ids.add(symbol.id()));
        return ids;
    }

    private static void validateSymbolDependencies(
            CpgPathElement element,
            Context context,
            Set<String> seen) {
        for (CpgNode.Symbol use : element.uses()) {
            List<CpgPathElement> definitions = context.definitions().getOrDefault(
                    use.id(), List.of());
            if (definitions.isEmpty()) continue;
            CpgPathElement definition = reachingDefinition(definitions, seen);
            if (definition == null) {
                if (startsUninitialized(use, context.path())) continue;
                throw unsupported(Reason.UNDETERMINED_DECLARATION_STATE, element,
                        "pointer '" + use.name() + "' is used before its first definition");
            }
            if (!element.dataDependencyIds().contains(definition.nodeId())) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "missing data dependency for symbol " + use.id());
            }
            boolean authoritative = context.path().dataDependencies().stream().anyMatch(
                    dependency -> dependency.producerId().equals(definition.nodeId())
                            && dependency.consumerId().equals(element.nodeId())
                            && dependency.symbolId().equals(use.id()));
            if (!authoritative) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "authoritative data dependency has the wrong symbol for " + use.id());
            }
            if (element.kind() == CpgPathElement.Kind.CONTROL_PREDICATE
                    && (definition.kind() == CpgPathElement.Kind.ALLOCATION
                            || definition.kind() == CpgPathElement.Kind.FIELD_WRITE)) {
                throw unsupported(Reason.UNSUPPORTED_RUNTIME_SEMANTICS, element,
                        "predicate depends on a runtime heap mutation");
            }
        }
    }

    private static CpgPathElement reachingDefinition(
            List<CpgPathElement> definitions, Set<String> seen) {
        CpgPathElement reaching = null;
        for (CpgPathElement candidate : definitions) {
            if (seen.contains(candidate.nodeId())) reaching = candidate;
        }
        return reaching;
    }

    private static void validateFieldDependencies(
            CpgPathElement element,
            Context context,
            Set<String> seen) {
        for (CpgNode.FieldAccess read : element.fieldAccesses()) {
            if (read.access() != CpgNode.AccessKind.READ) continue;
            List<CpgPathElement> stores = context.elementsById().values().stream()
                    .filter(candidate -> seen.contains(candidate.nodeId()))
                    .filter(candidate -> candidate.fieldAccesses().stream().anyMatch(access ->
                            access.access() == CpgNode.AccessKind.WRITE
                                    && access.baseSymbolId().equals(read.baseSymbolId())
                                    && access.fieldName().equals(read.fieldName())))
                    .toList();
            if (stores.isEmpty()) continue;
            CpgPathElement store = stores.getLast();
            if (!element.dataDependencyIds().contains(store.nodeId())) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "field read is missing dependency on store " + store.nodeId());
            }
            boolean authoritative = context.path().dataDependencies().stream().anyMatch(
                    dependency -> dependency.producerId().equals(store.nodeId())
                            && dependency.consumerId().equals(element.nodeId())
                            && dependency.symbolId().equals(read.baseSymbolId()));
            if (!authoritative) {
                throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                        "field dependency does not identify base symbol "
                                + read.baseSymbolId());
            }
        }
    }

    private static PathOperation translateElement(CpgPathElement element, Context context) {
        return switch (element.kind()) {
            case CONTROL_PREDICATE -> translatePredicate(element, context);
            case POINTER_ASSIGNMENT -> translatePointerAssignment(element, context);
            case SCALAR_ASSIGNMENT -> throw unsupported(
                    Reason.UNSUPPORTED_RUNTIME_SEMANTICS, element,
                    "backend IR has no scalar assignment operation");
            case FIELD_READ -> new PathOperation.Deref(
                    renderField(requireFieldExpression(element), context, element, null));
            case FIELD_WRITE -> translateFieldWrite(element, context);
            case ALLOCATION -> throw unsupported(
                    Reason.UNSUPPORTED_MEMORY_OPERATION, element,
                    "allocation size and runtime object lifetime are not represented safely");
            case DEALLOCATION -> translateDeallocation(element, context);
            case CALL -> throw unsupported(Reason.UNSUPPORTED_EXPRESSION, element,
                    "backend IR has no ordinary call operation");
            case TARGET -> translateTarget(element, context);
        };
    }

    private static PathOperation translatePredicate(CpgPathElement element, Context context) {
        if (!(element.expression() instanceof CpgExpression.Binary binary)) {
            throw unsupported(Reason.UNSUPPORTED_EXPRESSION, element,
                    "control predicate is not a binary expression");
        }
        CpgExpression.BinaryOperator operator = switch (element.branchPolarity()) {
            case TRUE -> binary.operator();
            case FALSE -> invert(binary.operator(), element);
            case UNCONDITIONAL -> throw unsupported(Reason.INCONSISTENT_PATH_DATA, element,
                    "control predicate has unconditional polarity");
        };
        if (operator != CpgExpression.BinaryOperator.EQUALS
                && operator != CpgExpression.BinaryOperator.NOT_EQUALS) {
            throw unsupported(Reason.UNSUPPORTED_OPERATOR, element,
                    "unsupported predicate operator " + operator);
        }

        boolean hasInteger = binary.left() instanceof CpgExpression.IntegerLiteral
                || binary.right() instanceof CpgExpression.IntegerLiteral;
        boolean pointerComparison = isPointerTerm(binary.left(), context)
                || isPointerTerm(binary.right(), context);
        if (hasInteger && !pointerComparison) {
            return translateNumericPredicate(binary, operator, context, element);
        }
        String left = renderPointerTerm(binary.left(), context, element);
        String right = renderPointerTerm(binary.right(), context, element);
        if ("NULL".equals(left) && "NULL".equals(right)) {
            throw unsupported(Reason.UNREPRESENTABLE_PATH_CONSTRAINT, element,
                    "backend cannot represent a NULL-to-NULL constraint");
        }
        if (operator == CpgExpression.BinaryOperator.NOT_EQUALS
                && definitelySamePointerField(binary.left(), binary.right(), element, context)) {
            throw unsupported(Reason.UNREPRESENTABLE_PATH_CONSTRAINT, element,
                    "backend cannot preserve pointer-field disequality through known aliases");
        }
        return new PathOperation.Constraint(left + " " + operatorText(operator) + " " + right);
    }

    private static boolean definitelySamePointerField(
            CpgExpression left,
            CpgExpression right,
            CpgPathElement current,
            Context context) {
        if (!(left instanceof CpgExpression.FieldRef leftField)
                || !(right instanceof CpgExpression.FieldRef rightField)
                || !leftField.fieldName().equals(rightField.fieldName())) {
            return false;
        }
        var aliases = new HashMap<AliasNode, Set<AliasNode>>();
        for (CpgPathElement element : context.path().elements()) {
            if (element == current) break;
            if (element.kind() == CpgPathElement.Kind.POINTER_ASSIGNMENT
                    && element.expression() instanceof CpgExpression.Binary assignment
                    && assignment.left() instanceof CpgExpression.SymbolRef destination) {
                AliasNode source = aliasNode(assignment.right(), context);
                if (source != null) {
                    connectAliases(aliases, AliasNode.symbol(destination.symbolId()), source);
                }
            }
            if (element.kind() == CpgPathElement.Kind.CONTROL_PREDICATE
                    && element.expression() instanceof CpgExpression.Binary predicate
                    && effectiveOperator(predicate.operator(), element) ==
                            CpgExpression.BinaryOperator.EQUALS) {
                AliasNode first = aliasNode(predicate.left(), context);
                AliasNode second = aliasNode(predicate.right(), context);
                if (first != null && second != null) {
                    connectAliases(aliases, first, second);
                }
            }
        }
        return definitelyAliased(aliases,
                AliasNode.symbol(leftField.baseSymbolId()),
                AliasNode.symbol(rightField.baseSymbolId()), new HashSet<>());
    }

    private static AliasNode aliasNode(CpgExpression expression, Context context) {
        return switch (expression) {
            case CpgExpression.SymbolRef symbol -> {
                CpgNode.Symbol resolved = context.symbols().get(symbol.symbolId());
                yield resolved != null && resolved.pointerDepth() == 1
                        ? AliasNode.symbol(symbol.symbolId()) : null;
            }
            case CpgExpression.FieldRef field -> {
                FieldModel declared;
                try {
                    declared = context.structure().requireField(field.fieldName());
                } catch (IllegalArgumentException ignored) {
                    yield null;
                }
                yield declared.kind() == FieldModel.Kind.POINTER
                        ? AliasNode.field(field.baseSymbolId(), field.fieldName()) : null;
            }
            case CpgExpression.AddressOf(var symbolId) ->
                    context.objects().containsKey(symbolId) ? AliasNode.symbol(symbolId) : null;
            case CpgExpression.NullLiteral ignored -> null;
            case CpgExpression.IntegerLiteral ignored -> null;
            case CpgExpression.Binary ignored -> null;
        };
    }

    private static void connectAliases(
            Map<AliasNode, Set<AliasNode>> aliases,
            AliasNode first,
            AliasNode second) {
        aliases.computeIfAbsent(first, ignored -> new HashSet<>()).add(second);
        aliases.computeIfAbsent(second, ignored -> new HashSet<>()).add(first);
    }

    private static boolean definitelyAliased(
            Map<AliasNode, Set<AliasNode>> aliases,
            AliasNode first,
            AliasNode second,
            Set<AliasPair> visited) {
        if (first.equals(second) || reachableAlias(aliases, first, second, new HashSet<>())) {
            return true;
        }
        var pair = new AliasPair(first, second);
        if (!visited.add(pair)) return false;
        Set<AliasNode> firstAliases = aliasComponent(aliases, first);
        Set<AliasNode> secondAliases = aliasComponent(aliases, second);
        for (AliasNode firstAlias : firstAliases) {
            if (!firstAlias.isField()) continue;
            for (AliasNode secondAlias : secondAliases) {
                if (secondAlias.isField()
                        && firstAlias.fieldName().equals(secondAlias.fieldName())
                        && definitelyAliased(aliases,
                                AliasNode.symbol(firstAlias.symbolId()),
                                AliasNode.symbol(secondAlias.symbolId()), visited)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<AliasNode> aliasComponent(
            Map<AliasNode, Set<AliasNode>> aliases,
            AliasNode node) {
        var result = new HashSet<AliasNode>();
        collectAliasComponent(aliases, node, result);
        return result;
    }

    private static void collectAliasComponent(
            Map<AliasNode, Set<AliasNode>> aliases,
            AliasNode node,
            Set<AliasNode> result) {
        if (!result.add(node)) return;
        aliases.getOrDefault(node, Set.of()).forEach(
                next -> collectAliasComponent(aliases, next, result));
    }

    private static boolean reachableAlias(
            Map<AliasNode, Set<AliasNode>> aliases,
            AliasNode current,
            AliasNode target,
            Set<AliasNode> visited) {
        if (current.equals(target)) return true;
        if (!visited.add(current)) return false;
        return aliases.getOrDefault(current, Set.of()).stream()
                .anyMatch(next -> reachableAlias(aliases, next, target, visited));
    }

    private static CpgExpression.BinaryOperator effectiveOperator(
            CpgExpression.BinaryOperator operator,
            CpgPathElement element) {
        return element.branchPolarity() == CpgPathElement.BranchPolarity.FALSE
                ? invert(operator, element)
                : operator;
    }

    private static PathOperation translateNumericPredicate(
            CpgExpression.Binary binary,
            CpgExpression.BinaryOperator operator,
            Context context,
            CpgPathElement element) {
        if (operator != CpgExpression.BinaryOperator.EQUALS) {
            throw unsupported(Reason.UNREPRESENTABLE_PATH_CONSTRAINT, element,
                    "backend supports integer field equality only");
        }
        CpgExpression fieldExpression;
        CpgExpression.IntegerLiteral literal;
        if (binary.left() instanceof CpgExpression.IntegerLiteral value) {
            literal = value;
            fieldExpression = binary.right();
        } else if (binary.right() instanceof CpgExpression.IntegerLiteral value) {
            literal = value;
            fieldExpression = binary.left();
        } else {
            throw unsupported(Reason.UNREPRESENTABLE_PATH_CONSTRAINT, element,
                    "numeric constraint requires one integer literal");
        }
        if (!(fieldExpression instanceof CpgExpression.FieldRef field)) {
            throw unsupported(Reason.UNREPRESENTABLE_PATH_CONSTRAINT, element,
                    "backend supports integer constraints on fields only");
        }
        String rendered = renderField(field, context, element, FieldModel.Kind.INT);
        return new PathOperation.Constraint(rendered + " == " + literal.value());
    }

    private static PathOperation translatePointerAssignment(
            CpgPathElement element,
            Context context) {
        CpgExpression.Binary assignment = requireAssignment(element);
        if (!(assignment.left() instanceof CpgExpression.SymbolRef left)) {
            throw unsupported(Reason.UNSUPPORTED_POINTER_OPERATION, element,
                    "pointer assignment destination must be a symbol");
        }
        String lhs = renderPointerSymbol(left.symbolId(), context, element);
        String rhs = renderPointerTerm(assignment.right(), context, element);
        return new PathOperation.Assign(lhs, rhs);
    }

    private static PathOperation translateFieldWrite(
            CpgPathElement element,
            Context context) {
        CpgExpression.Binary assignment = requireAssignment(element);
        if (!(assignment.left() instanceof CpgExpression.FieldRef destination)) {
            throw unsupported(Reason.UNSUPPORTED_FIELD_ACCESS, element,
                    "field store destination must be a one-level field");
        }
        if (isPointerTerm(destination, context)) {
            return new PathOperation.Assign(
                    renderField(destination, context, element, FieldModel.Kind.POINTER),
                    renderPointerTerm(assignment.right(), context, element));
        }
        String lhs = renderField(destination, context, element, FieldModel.Kind.INT);
        CpgExpression source = assignment.right();
        if (source instanceof CpgExpression.IntegerLiteral literal) {
            return new PathOperation.Assign(lhs, String.valueOf(literal.value()));
        }
        if (source instanceof CpgExpression.FieldRef origin && !isPointerTerm(origin, context)) {
            return new PathOperation.Assign(
                    lhs, renderField(origin, context, element, FieldModel.Kind.INT));
        }
        throw unsupported(Reason.UNSUPPORTED_EXPRESSION, element,
                "integer field store requires an integer literal or an integer field");
    }

    private static PathOperation translateDeallocation(
            CpgPathElement element,
            Context context) {
        CpgNode.Call call = requireCall(element);
        if (call.kind() != CpgNode.CallKind.FREE || !"free".equals(call.name())
                || call.argumentSymbolIds().size() != 1) {
            throw unsupported(Reason.UNSUPPORTED_MEMORY_OPERATION, element,
                    "deallocation requires one direct free argument");
        }
        String symbolId = call.argumentSymbolIds().getFirst();
        CpgNode.Symbol symbol = resolveSymbol(symbolId, context, element);
        requirePointer(symbol, context, element);
        return new PathOperation.Free(symbol.name());
    }

    private static PathOperation translateTarget(CpgPathElement element, Context context) {
        if (element.call() != null) {
            if (element.call().kind() == CpgNode.CallKind.FREE) {
                return translateDeallocation(element, context);
            }
            throw unsupported(Reason.UNSUPPORTED_EXPRESSION, element,
                    "backend IR cannot represent a target call");
        }
        CpgExpression.FieldRef field = requireFieldExpression(element);
        return new PathOperation.Deref(renderField(field, context, element, null));
    }

    private static CpgExpression.Binary requireAssignment(CpgPathElement element) {
        if (!(element.expression() instanceof CpgExpression.Binary binary)
                || binary.operator() != CpgExpression.BinaryOperator.ASSIGN) {
            throw unsupported(Reason.UNSUPPORTED_EXPRESSION, element,
                    "assignment element has no structured ASSIGN expression");
        }
        return binary;
    }

    private static CpgExpression.FieldRef requireFieldExpression(CpgPathElement element) {
        if (!(element.expression() instanceof CpgExpression.FieldRef field)) {
            throw unsupported(Reason.UNSUPPORTED_FIELD_ACCESS, element,
                    "field operation has no one-level field expression");
        }
        return field;
    }

    private static CpgNode.Call requireCall(CpgPathElement element) {
        if (element.call() == null) {
            throw unsupported(Reason.UNSUPPORTED_MEMORY_OPERATION, element,
                    "memory operation has no structured call semantics");
        }
        return element.call();
    }

    private static String renderPointerTerm(
            CpgExpression expression,
            Context context,
            CpgPathElement element) {
        return switch (expression) {
            case CpgExpression.SymbolRef(var symbolId) ->
                    renderPointerSymbol(symbolId, context, element);
            case CpgExpression.AddressOf(var symbolId) ->
                    renderObjectSymbol(symbolId, context, element);
            case CpgExpression.NullLiteral ignored -> "NULL";
            case CpgExpression.FieldRef field ->
                    renderField(field, context, element, FieldModel.Kind.POINTER);
            case CpgExpression.IntegerLiteral literal -> {
                if (literal.value() != 0) {
                    throw unsupported(Reason.UNSUPPORTED_POINTER_OPERATION, element,
                            "integer literal " + literal.value()
                                    + " cannot be used as a pointer");
                }
                yield "NULL";
            }
            case CpgExpression.Binary ignored -> throw unsupported(
                    Reason.UNSUPPORTED_EXPRESSION, element,
                    "nested pointer expression is unsupported");
        };
    }

    private static boolean isPointerTerm(CpgExpression expression, Context context) {
        return switch (expression) {
            case CpgExpression.SymbolRef(var symbolId) -> {
                CpgNode.Symbol symbol = context.symbols().get(symbolId);
                yield symbol != null && symbol.pointerDepth() > 0;
            }
            case CpgExpression.FieldRef field -> {
                FieldModel declared;
                try {
                    declared = context.structure().requireField(field.fieldName());
                } catch (IllegalArgumentException ignored) {
                    yield false;
                }
                yield declared.kind() == FieldModel.Kind.POINTER;
            }
            case CpgExpression.AddressOf(var symbolId) -> context.objects().containsKey(symbolId);
            case CpgExpression.NullLiteral ignored -> true;
            case CpgExpression.IntegerLiteral ignored -> false;
            case CpgExpression.Binary ignored -> false;
        };
    }

    private static String renderPointerSymbol(
            String symbolId,
            Context context,
            CpgPathElement element) {
        CpgNode.Symbol symbol = resolveSymbol(symbolId, context, element);
        requirePointer(symbol, context, element);
        return symbol.name();
    }

    private static String renderField(
            CpgExpression.FieldRef field,
            Context context,
            CpgPathElement element,
            FieldModel.Kind expectedKind) {
        CpgNode.Symbol base = resolveSymbol(field.baseSymbolId(), context, element);
        if (!context.objects().containsKey(base.id())) {
            requirePointer(base, context, element);
        }
        if (!field.ownerTypeId().equals(context.rootTypeId())) {
            throw unsupported(Reason.UNSUPPORTED_FIELD_ACCESS, element,
                    "field owner type " + field.ownerTypeId()
                            + " differs from entry pointer type " + context.rootTypeId());
        }
        FieldModel declared;
        try {
            declared = context.structure().requireField(field.fieldName());
        } catch (IllegalArgumentException error) {
            throw unsupported(Reason.UNSUPPORTED_FIELD_ACCESS, element, error.getMessage());
        }
        if (expectedKind != null && declared.kind() != expectedKind) {
            throw unsupported(Reason.UNSUPPORTED_FIELD_ACCESS, element,
                    "field " + field.fieldName() + " is not " + expectedKind);
        }
        return base.name() + "." + field.fieldName();
    }

    private static String renderObjectSymbol(
            String symbolId,
            Context context,
            CpgPathElement element) {
        CpgNode.Symbol symbol = resolveSymbol(symbolId, context, element);
        if (!context.objects().containsKey(symbolId)) {
            throw unsupported(Reason.UNSUPPORTED_POINTER_OPERATION, element,
                    "address of " + symbolId + " is not the address of a declared local object");
        }
        return symbol.name();
    }

    private static CpgNode.Symbol resolveSymbol(
            String symbolId,
            Context context,
            CpgPathElement element) {
        CpgNode.Symbol symbol = context.symbols().get(symbolId);
        if (symbol == null) {
            throw unsupported(Reason.UNRESOLVED_SYMBOL, element,
                    "expression references missing symbol " + symbolId);
        }
        return symbol;
    }

    private static void requirePointer(
            CpgNode.Symbol symbol,
            Context context,
            CpgPathElement element) {
        if (symbol.pointerDepth() != 1) {
            throw unsupported(Reason.UNSUPPORTED_POINTER_OPERATION, element,
                    "symbol " + symbol.id() + " does not have pointer depth one");
        }
        if (!symbol.typeId().equals(context.rootTypeId())) {
            throw unsupported(Reason.UNSUPPORTED_POINTER_OPERATION, element,
                    "symbol " + symbol.id() + " has incompatible pointer type "
                            + symbol.typeId());
        }
    }

    private static void requirePointerDepth(
            CpgNode.Symbol symbol,
            CpgPathElement element) {
        if (symbol.pointerDepth() != 1) {
            throw unsupported(Reason.UNSUPPORTED_POINTER_OPERATION, element,
                    "symbol " + symbol.id() + " does not have pointer depth one");
        }
    }

    private static CpgExpression.BinaryOperator invert(
            CpgExpression.BinaryOperator operator,
            CpgPathElement element) {
        return switch (operator) {
            case EQUALS -> CpgExpression.BinaryOperator.NOT_EQUALS;
            case NOT_EQUALS -> CpgExpression.BinaryOperator.EQUALS;
            case ASSIGN -> throw unsupported(Reason.UNSUPPORTED_OPERATOR, element,
                    "cannot invert assignment as a predicate");
        };
    }

    private static String operatorText(CpgExpression.BinaryOperator operator) {
        return switch (operator) {
            case EQUALS -> "==";
            case NOT_EQUALS -> "!=";
            case ASSIGN -> throw new IllegalArgumentException(
                    "assignment is not a constraint operator");
        };
    }

    private static OperationProvenance toProvenance(
            int index,
            CpgPathElement element,
            PathOperation operation,
            Context context) {
        CpgPathProvenance source = element.provenance();
        return new OperationProvenance(
                index,
                phase(element, context),
                source.location(),
                source.function(),
                source.cpgNodeIds(),
                source.diagnosticCode(),
                explanation(element, operation));
    }

    private static OperationProvenance toObjectProvenance(
            int index,
            CpgPathElement element,
            CpgNode.Symbol object) {
        CpgPathProvenance source = element.provenance();
        var nodeIds = new ArrayList<String>(source.cpgNodeIds().size() + 1);
        nodeIds.add(object.declarationId());
        nodeIds.addAll(source.cpgNodeIds());
        return new OperationProvenance(
                index,
                OperationPhase.RUNTIME_PATH_OPERATION,
                source.location(),
                source.function(),
                nodeIds,
                source.diagnosticCode(),
                "declaration of local object '" + object.name() + "' before " + element.nodeId());
    }

    private static OperationProvenance toDeclarationProvenance(
            int index,
            CpgPathElement element,
            CpgNode.Symbol symbol,
            DeclaredState state) {
        CpgPathProvenance source = element.provenance();
        var nodeIds = new ArrayList<String>(source.cpgNodeIds().size() + 1);
        nodeIds.add(symbol.declarationId());
        nodeIds.addAll(source.cpgNodeIds());
        return new OperationProvenance(
                index,
                OperationPhase.RUNTIME_PATH_OPERATION,
                source.location(),
                source.function(),
                nodeIds,
                source.diagnosticCode(),
                declarationExplanation(element, symbol.name(), state));
    }

    private static OperationPhase phase(CpgPathElement element, Context context) {
        return switch (element.category()) {
            case PATH_CONDITION -> element.uses().stream()
                    .anyMatch(symbol -> context.definitions().containsKey(symbol.id())
                            || (symbol.pointerDepth() > 0
                                    && context.path().declarations().containsKey(symbol.id())))
                    || followsHeapMutation(element, context)
                    ? OperationPhase.RUNTIME_PATH_OPERATION
                    : OperationPhase.INITIAL_STATE_CONSTRAINT;
            case RUNTIME_EVENT -> OperationPhase.RUNTIME_PATH_OPERATION;
            case TARGET_OPERATION -> OperationPhase.TARGET_OPERATION;
        };
    }

    private static boolean followsHeapMutation(CpgPathElement current, Context context) {
        for (CpgPathElement element : context.path().elements()) {
            if (element == current) return false;
            if (element.kind() == CpgPathElement.Kind.ALLOCATION
                    || element.kind() == CpgPathElement.Kind.DEALLOCATION
                    || element.kind() == CpgPathElement.Kind.FIELD_WRITE) {
                return true;
            }
        }
        return false;
    }

    private static String explanation(CpgPathElement element, PathOperation operation) {
        return switch (operation) {
            case PathOperation.Constraint ignored ->
                    "required branch of CPG predicate " + element.nodeId();
            case PathOperation.Assign ignored ->
                    "runtime CPG assignment " + element.nodeId();
            case PathOperation.Malloc ignored ->
                    "runtime CPG allocation " + element.nodeId();
            case PathOperation.Free ignored -> element.kind() == CpgPathElement.Kind.TARGET
                    ? "selected CPG target " + element.nodeId()
                    : "runtime CPG deallocation " + element.nodeId();
            case PathOperation.Deref ignored -> element.kind() == CpgPathElement.Kind.TARGET
                    ? "selected CPG target " + element.nodeId()
                    : "runtime CPG field read " + element.nodeId();
            case PathOperation.Declare declaration ->
                    declarationExplanation(element, declaration.var(), null);
            case PathOperation.AddrOf ignored -> throw new IllegalStateException(
                    "the translator does not produce address-of declarations");
            case PathOperation.EnterScope ignored -> throw new IllegalStateException(
                    "the translator does not produce scope entries");
            case PathOperation.LeaveScope ignored -> throw new IllegalStateException(
                    "the translator does not produce scope exits");
            case PathOperation.Calloc ignored -> throw new IllegalStateException(
                    "the translator does not produce calloc");
            case PathOperation.New ignored -> throw new IllegalStateException(
                    "the translator does not produce new");
            case PathOperation.NewArray ignored -> throw new IllegalStateException(
                    "the translator does not produce new[]");
            case PathOperation.Delete ignored -> throw new IllegalStateException(
                    "the translator does not produce delete");
            case PathOperation.DeleteArray ignored -> throw new IllegalStateException(
                    "the translator does not produce delete[]");
        };
    }

    private static String declarationExplanation(
            CpgPathElement element,
            String variable,
            DeclaredState state) {
        String text = "declaration of local pointer '" + variable + "' before "
                + element.nodeId();
        if (state == null) return text;
        if (state.note() != null) return text + state.note();
        if (!state.initializer()) return text;
        return state.initial() instanceof PointerValue.NullPtr
                ? text + ", initialized with NULL by it"
                : text + ", initialized by it";
    }

    private static void requireIdentifier(CpgNode.Symbol symbol, CpgPathElement element) {
        if (!C_IDENTIFIER.matcher(symbol.name()).matches() || "NULL".equals(symbol.name())) {
            throw unsupported(Reason.UNRESOLVED_SYMBOL, element,
                    "symbol has invalid backend name '" + symbol.name() + "'");
        }
    }

    private static List<CpgNode.Symbol> concat(
            List<CpgNode.Symbol> first,
            List<CpgNode.Symbol> second) {
        var result = new ArrayList<CpgNode.Symbol>(first.size() + second.size());
        result.addAll(first);
        result.addAll(second);
        return result;
    }

    private static Map<String, List<CpgPathElement>> copyDefinitions(
            Map<String, List<CpgPathElement>> definitions) {
        var copy = new LinkedHashMap<String, List<CpgPathElement>>();
        definitions.forEach((key, value) -> copy.put(key, List.copyOf(value)));
        return Map.copyOf(copy);
    }

    private static UnsupportedCpgTranslationException unsupported(
            Reason reason,
            CpgPathElement element,
            String message) {
        CpgPathProvenance provenance = element.provenance();
        return new UnsupportedCpgTranslationException(
                reason,
                element.nodeId(),
                provenance.location(),
                provenance.diagnosticCode(),
                message);
    }

    private record Context(
            StructureModel structure,
            Map<String, CpgNode.Symbol> symbols,
            Map<String, List<CpgPathElement>> definitions,
            Map<String, CpgPathElement> elementsById,
            CpgNode.Symbol entryPointer,
            String rootTypeId,
            Map<String, List<CpgNode.Symbol>> declarationsBefore,
            Map<String, ExtractedCpgPath.Declaration> objects,
            Map<String, List<CpgNode.Symbol>> objectsBefore,
            Map<String, List<CpgPathElement>> mentions,
            ExtractedCpgPath path) {}

    private record FirstMention(
            CpgPathElement element, CpgNode.Symbol symbol, boolean definition) {}

    private record AliasNode(String symbolId, String fieldName) {
        private static AliasNode symbol(String symbolId) {
            return new AliasNode(symbolId, null);
        }

        private static AliasNode field(String baseSymbolId, String fieldName) {
            return new AliasNode(baseSymbolId, fieldName);
        }

        private boolean isField() {
            return fieldName != null;
        }

        private String sortKey() {
            return symbolId + "\0" + (fieldName == null ? "" : fieldName);
        }
    }

    private record AliasPair(AliasNode first, AliasNode second) {
        private AliasPair {
            if (first.sortKey().compareTo(second.sortKey()) > 0) {
                AliasNode swap = first;
                first = second;
                second = swap;
            }
        }
    }
}
