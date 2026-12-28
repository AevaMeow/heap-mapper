package heapmapper.generator;

import heapmapper.model.AllocationFamily;
import heapmapper.model.FieldModel;
import heapmapper.model.LifetimeState;
import heapmapper.model.MappingResult;
import heapmapper.model.MemoryObject;
import heapmapper.model.MemoryOrigin;
import heapmapper.model.PointerValue;
import heapmapper.model.StructureModel;
import heapmapper.reachability.ReachabilityAnalyzer;
import heapmapper.reachability.ReachabilityAnalyzer.Snapshot;
import heapmapper.reachability.ReachabilityAnalyzer.UndeterminedLink;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS;
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT;
import static heapmapper.generator.GeneratedTestDataException.Reason;

/** Checks the entry structure and the generated object graph with the reachability analysis. */
final class InputStructureValidator {

    private static final PointerValue NULL = new PointerValue.NullPtr();

    private InputStructureValidator() {}

    static void validateEntryStructure(MappingResult mapping, Integer rootAddress) {
        StructureModel structure = mapping.structure();
        Map<Integer, MemoryObject> entry = mapping.inputStructure();
        requireDeclaredFields(structure, entry);
        requireSupportedLinks(entry);
        List<Integer> roots = new ArrayList<>();
        if (rootAddress != null) roots.add(rootAddress);
        Snapshot snapshot = ReachabilityAnalyzer.analyse(structure, entry, roots);
        if (snapshot instanceof Snapshot.Inconclusive inconclusive) {
            if (!inconclusive.missing().isEmpty()) {
                throw new GeneratedTestDataException(Reason.UNRESOLVED_INPUT_ADDRESS,
                        rootAddress != null && inconclusive.missing().contains(rootAddress)
                                ? "pseudo-address is not a complete input object: " + rootAddress
                                : "input structure references pseudo-addresses outside the input objects: "
                                        + inconclusive.missing());
            }
            Set<Integer> unlinked = new TreeSet<>(entry.keySet());
            unlinked.removeAll(inconclusive.reachable());
            unlinked.removeAll(inconclusive.expired());
            throw new GeneratedTestDataException(Reason.MISSING_POINTER_RELATION,
                    "input objects without a known link from the entry pointer: " + unlinked
                            + " (undetermined links: " + describe(inconclusive.undetermined()) + ")");
        }
        var conclusive = (Snapshot.Conclusive) snapshot;
        if (conclusive.unreachable().isEmpty()) return;
        String message = roots.isEmpty()
                ? "NULL root witness contains independent input objects: " + conclusive.unreachable()
                : "input objects are not reachable from the entry pointer: " + conclusive.unreachable();
        throw new GeneratedTestDataException(Reason.UNREACHABLE_INPUT_OBJECT, message);
    }

    static void validateGeneratedStructure(
            GeneratedTestData data,
            Map<String, GeneratedTestData.HeapObject> objects,
            AllocationFamily inputFamily) {
        Map<String, Integer> addresses = new HashMap<>();
        objects.keySet().stream().sorted().forEach(id -> addresses.put(id, addresses.size() + 1));
        Map<Integer, String> identifiers = new HashMap<>();
        addresses.forEach((id, address) -> identifiers.put(address, id));
        List<Integer> roots = new ArrayList<>();
        if (data.root() instanceof GeneratedTestData.ObjectReference reference) {
            Integer root = addresses.get(reference.objectId());
            if (root == null) {
                throw new GeneratedTestDataException(Reason.DANGLING_INPUT_REFERENCE,
                        "root graph references missing object " + reference.objectId());
            }
            roots.add(root);
        }
        Map<Integer, MemoryObject> snapshot = new LinkedHashMap<>();
        objects.forEach((id, object) -> snapshot.put(
                addresses.get(id), typedObject(addresses, object, inputFamily)));
        Snapshot analysed = ReachabilityAnalyzer.analyse(data.structure(), snapshot, roots);
        if (analysed instanceof Snapshot.Inconclusive inconclusive) {
            throw new GeneratedTestDataException(Reason.DANGLING_INPUT_REFERENCE,
                    "generated graph references missing pseudo-addresses " + inconclusive.missing());
        }
        Set<Integer> unreachable = ((Snapshot.Conclusive) analysed).unreachable();
        if (unreachable.isEmpty()) return;
        Set<String> orphaned = new TreeSet<>();
        unreachable.forEach(address -> orphaned.add(identifiers.get(address)));
        throw new GeneratedTestDataException(Reason.UNREACHABLE_INPUT_OBJECT,
                "generated objects are unreachable from root: " + orphaned);
    }

    static void validateEntryConsistency(GeneratedTestData data, MappingResult mapping) {
        StructureModel structure = mapping.structure();
        Map<Integer, MemoryObject> entry = mapping.inputStructure();
        requireDeclaredFields(structure, entry);
        requireSupportedLinks(entry);
        Map<String, Integer> addresses = data.metadata().witnessPseudoAddresses();
        Map<Integer, String> identifiers = new HashMap<>();
        addresses.forEach((id, address) -> identifiers.put(address, id));
        for (GeneratedTestData.HeapObject object : data.objects()) {
            MemoryObject witnessed = entry.get(addresses.get(object.id()));
            if (witnessed == null) {
                throw new GeneratedTestDataException(Reason.INCONSISTENT_OBJECT_IDENTITY,
                        "generated object " + object.id() + " has no entry structure object");
            }
            for (FieldModel field : structure.integerFields()) {
                GeneratedTestData.ScalarValue generated = object.scalarFields().get(field.name());
                Integer value = witnessed.scalarFields().get(field.name());
                boolean consistent = value == null
                        ? generated.origin() == UNCONSTRAINED_DEFAULT
                        : generated.origin() == BACKEND_WITNESS && generated.value() == value;
                if (!consistent) throw mismatch(object.id(), field.name());
            }
            for (FieldModel field : structure.pointerFields()) {
                GeneratedTestData.PointerValue generated = object.pointerFields().get(field.name());
                PointerValue link = witnessed.pointerFields().get(field.name());
                boolean consistent;
                if (link == null || link instanceof PointerValue.UnknownPtr) {
                    consistent = generated instanceof GeneratedTestData.NullPointer pointer
                            && pointer.origin() == UNCONSTRAINED_DEFAULT;
                } else if (link instanceof PointerValue.NullPtr) {
                    consistent = generated instanceof GeneratedTestData.NullPointer pointer
                            && pointer.origin() == BACKEND_WITNESS;
                } else {
                    consistent = generated instanceof GeneratedTestData.ObjectReference reference
                            && reference.origin() == BACKEND_WITNESS
                            && reference.objectId().equals(identifiers.get(
                                    ((PointerValue.KnownPtr) link).address()));
                }
                if (!consistent) throw mismatch(object.id(), field.name());
            }
        }
    }

    private static void requireDeclaredFields(StructureModel structure, Map<Integer, MemoryObject> entry) {
        Set<String> pointers = new HashSet<>();
        Set<String> integers = new HashSet<>();
        structure.pointerFields().forEach(field -> pointers.add(field.name()));
        structure.integerFields().forEach(field -> integers.add(field.name()));
        Set<String> undeclared = new TreeSet<>();
        entry.forEach((address, object) -> {
            if (object == null || object.address() != address) {
                throw new GeneratedTestDataException(Reason.INCONSISTENT_OBJECT_IDENTITY,
                        "input structure does not store object " + address + " under its own pseudo-address");
            }
            object.pointerFields().forEach((field, value) -> {
                if (!pointers.contains(field)) undeclared.add(field + " of object " + address);
            });
            object.scalarFields().forEach((field, value) -> {
                if (!integers.contains(field)) undeclared.add(field + " of object " + address);
            });
        });
        if (!undeclared.isEmpty()) {
            throw new GeneratedTestDataException(Reason.INCOMPLETE_INITIAL_STATE,
                    "input structure contains fields not declared by " + structure.name() + ": "
                            + undeclared);
        }
    }

    private static void requireSupportedLinks(Map<Integer, MemoryObject> entry) {
        entry.forEach((address, object) -> object.pointerFields().forEach((field, value) -> {
            if (value instanceof PointerValue.UninitializedPtr) {
                throw new GeneratedTestDataException(Reason.UNSUPPORTED_POINTER_STATE,
                        "input structure object " + address + " field " + field
                                + " holds an uninitialized pointer");
            }
        }));
    }

    private static String describe(Set<UndeterminedLink> links) {
        return links.stream()
                .map(link -> link.address() + "." + link.field() + "/" + link.reason())
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private static MemoryObject typedObject(
            Map<String, Integer> addresses,
            GeneratedTestData.HeapObject object,
            AllocationFamily inputFamily) {
        Map<String, PointerValue> links = new LinkedHashMap<>();
        object.pointerFields().forEach((field, value) -> {
            if (value instanceof GeneratedTestData.NullPointer) {
                links.put(field, NULL);
                return;
            }
            Integer target = addresses.get(((GeneratedTestData.ObjectReference) value).objectId());
            if (target == null) {
                throw new GeneratedTestDataException(Reason.DANGLING_INPUT_REFERENCE,
                        "object " + object.id() + " references missing pseudo-address");
            }
            links.put(field, new PointerValue.KnownPtr(target));
        });
        return new MemoryObject(addresses.get(object.id()), MemoryOrigin.HEAP, inputFamily,
                LifetimeState.LIVE, null, true, links, Map.of());
    }

    private static GeneratedTestDataException mismatch(String objectId, String field) {
        return new GeneratedTestDataException(Reason.BACKEND_RESULT_MISMATCH,
                "generated object " + objectId + " field " + field
                        + " differs from the backend entry structure");
    }
}
