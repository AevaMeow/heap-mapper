package heapmapper.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record MemoryObject(
        int address,
        MemoryOrigin origin,
        AllocationFamily allocationFamily,
        LifetimeState lifetime,
        LifetimeEndReason endReason,
        boolean input,
        Map<String, PointerValue> pointerFields,
        Map<String, Integer> scalarFields) {

    public MemoryObject {
        Objects.requireNonNull(origin, "object origin");
        Objects.requireNonNull(allocationFamily, "allocation family");
        Objects.requireNonNull(lifetime, "object lifetime");
        if (lifetime == LifetimeState.EXPIRED) {
            Objects.requireNonNull(endReason, "lifetime end reason");
        } else if (endReason != null) {
            throw new IllegalArgumentException("live object must not have a lifetime end reason");
        }
        boolean heapFamily = isHeapFamily(allocationFamily);
        switch (origin) {
            case HEAP -> {
                if (!heapFamily && allocationFamily != AllocationFamily.UNKNOWN) {
                    throw new IllegalArgumentException(
                            "heap object must have a heap allocation family: " + allocationFamily);
                }
            }
            case AUTOMATIC, STATIC -> {
                if (allocationFamily != AllocationFamily.NONE) {
                    throw new IllegalArgumentException(
                            origin + " object must not have an allocation family: " + allocationFamily);
                }
            }
            case UNKNOWN -> {
                if (allocationFamily != AllocationFamily.UNKNOWN) {
                    throw new IllegalArgumentException(
                            "object of unknown origin must have an unknown allocation family: "
                                    + allocationFamily);
                }
            }
        }
        if (input && (origin != MemoryOrigin.HEAP || !heapFamily)) {
            throw new IllegalArgumentException(
                    "input object must be a heap object with a known allocation family");
        }
        pointerFields = immutableCopy(pointerFields, "pointer fields",
                "pointer field name", "pointer field value");
        scalarFields = immutableCopy(scalarFields, "scalar fields",
                "scalar field name", "scalar field value");
    }

    public static MemoryObject heap(int address, AllocationFamily family, boolean input) {
        return new MemoryObject(address, MemoryOrigin.HEAP, family,
                LifetimeState.LIVE, null, input, Map.of(), Map.of());
    }

    public static MemoryObject automatic(int address) {
        return new MemoryObject(address, MemoryOrigin.AUTOMATIC, AllocationFamily.NONE,
                LifetimeState.LIVE, null, false, Map.of(), Map.of());
    }

    public static MemoryObject staticObject(int address) {
        return new MemoryObject(address, MemoryOrigin.STATIC, AllocationFamily.NONE,
                LifetimeState.LIVE, null, false, Map.of(), Map.of());
    }

    public static MemoryObject unknownOrigin(int address) {
        return new MemoryObject(address, MemoryOrigin.UNKNOWN, AllocationFamily.UNKNOWN,
                LifetimeState.LIVE, null, false, Map.of(), Map.of());
    }

    public MemoryObject expire(LifetimeEndReason reason) {
        Objects.requireNonNull(reason, "lifetime end reason");
        if (lifetime != LifetimeState.LIVE) {
            throw new IllegalArgumentException(
                    "object " + address + " has already ended its lifetime");
        }
        if (reason == LifetimeEndReason.DEALLOCATED
                && origin != MemoryOrigin.HEAP && origin != MemoryOrigin.UNKNOWN) {
            throw new IllegalArgumentException(
                    "only heap objects can be deallocated: " + origin);
        }
        if (reason == LifetimeEndReason.SCOPE_EXIT && origin != MemoryOrigin.AUTOMATIC) {
            throw new IllegalArgumentException(
                    "only automatic objects can end their lifetime with a scope exit: " + origin);
        }
        return new MemoryObject(address, origin, allocationFamily,
                LifetimeState.EXPIRED, reason, input, pointerFields, scalarFields);
    }

    public MemoryObject withPointerField(String field, PointerValue value) {
        requireLive("modify");
        Objects.requireNonNull(field, "pointer field name");
        Objects.requireNonNull(value, "pointer field value");
        Map<String, PointerValue> fields = new LinkedHashMap<>(pointerFields);
        fields.put(field, value);
        return new MemoryObject(address, origin, allocationFamily, lifetime, endReason, input,
                fields, scalarFields);
    }

    public MemoryObject withScalarField(String field, int value) {
        requireLive("modify");
        Objects.requireNonNull(field, "scalar field name");
        Map<String, Integer> fields = new LinkedHashMap<>(scalarFields);
        fields.put(field, value);
        return new MemoryObject(address, origin, allocationFamily, lifetime, endReason, input,
                pointerFields, fields);
    }

    private void requireLive(String action) {
        if (lifetime != LifetimeState.LIVE) {
            throw new IllegalArgumentException(
                    "cannot " + action + " object " + address + " whose lifetime has ended");
        }
    }

    public static boolean isHeapFamily(AllocationFamily family) {
        return family == AllocationFamily.MALLOC
                || family == AllocationFamily.NEW_SCALAR
                || family == AllocationFamily.NEW_ARRAY;
    }

    private static <K, V> Map<K, V> immutableCopy(
            Map<K, V> source, String mapLabel, String keyLabel, String valueLabel) {
        Objects.requireNonNull(source, mapLabel);
        Map<K, V> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(
                Objects.requireNonNull(key, keyLabel),
                Objects.requireNonNull(value, valueLabel)));
        return Collections.unmodifiableMap(copy);
    }
}
