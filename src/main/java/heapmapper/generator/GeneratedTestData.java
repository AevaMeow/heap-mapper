package heapmapper.generator;

import heapmapper.extractor.OperationProvenance;
import heapmapper.model.ResultStatus;
import heapmapper.model.StructureModel;
import heapmapper.model.ViolationKind;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A concrete, fully initialized heap state to materialize before a target call. */
public record GeneratedTestData(
        String rootVariable,
        String targetFunction,
        PointerValue root,
        StructureModel structure,
        List<HeapObject> objects,
        GenerationMetadata metadata) {

    public enum ValueOrigin {
        BACKEND_WITNESS,
        UNCONSTRAINED_DEFAULT
    }

    public sealed interface PointerValue permits NullPointer, ObjectReference {
        ValueOrigin origin();
    }

    public record NullPointer(ValueOrigin origin) implements PointerValue {
        public NullPointer {
            Objects.requireNonNull(origin, "NULL value origin");
        }
    }

    public record ObjectReference(String objectId, ValueOrigin origin)
            implements PointerValue {
        public ObjectReference {
            requireText(objectId, "referenced object id");
            Objects.requireNonNull(origin, "object reference origin");
        }
    }

    public record ScalarValue(int value, ValueOrigin origin) {
        public ScalarValue {
            Objects.requireNonNull(origin, "scalar value origin");
        }
    }

    public record HeapObject(
            String id,
            String structureType,
            Map<String, ScalarValue> scalarFields,
            Map<String, PointerValue> pointerFields) {
        public HeapObject {
            requireText(id, "generated object id");
            requireText(structureType, "generated object type");
            scalarFields = immutableMap(scalarFields, "generated scalar fields");
            pointerFields = immutableMap(pointerFields, "generated pointer fields");
        }
    }

    public record GenerationMetadata(
            ResultStatus replayStatus,
            ViolationKind replayViolationKind,
            Integer terminalOperationIndex,
            Map<String, Integer> witnessPseudoAddresses,
            List<OperationProvenance> operationProvenance) {
        public GenerationMetadata {
            Objects.requireNonNull(replayStatus, "backend replay status");
            witnessPseudoAddresses = immutableMap(
                    witnessPseudoAddresses, "witness pseudo-addresses");
            operationProvenance = List.copyOf(Objects.requireNonNull(
                    operationProvenance, "operation provenance"));
        }
    }

    public GeneratedTestData {
        requireText(rootVariable, "generated root variable");
        requireText(targetFunction, "generated target function");
        Objects.requireNonNull(root, "generated root value");
        Objects.requireNonNull(structure, "generated structure");
        objects = List.copyOf(Objects.requireNonNull(objects, "generated objects"));
        Objects.requireNonNull(metadata, "generation metadata");
    }

    public Map<String, HeapObject> objectsById() {
        var result = new LinkedHashMap<String, HeapObject>();
        objects.forEach(object -> result.put(object.id(), object));
        return Collections.unmodifiableMap(result);
    }

    private static <K, V> Map<K, V> immutableMap(Map<K, V> values, String label) {
        Objects.requireNonNull(values, label);
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
    }
}
