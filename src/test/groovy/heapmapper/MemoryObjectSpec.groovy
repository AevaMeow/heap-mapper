package heapmapper

import heapmapper.model.AllocationFamily
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MemoryObject
import heapmapper.model.MemoryOrigin
import heapmapper.model.PointerValue
import spock.lang.Specification

class MemoryObjectSpec extends Specification {

    private static final LifetimeState LIVE = LifetimeState.LIVE
    private static final LifetimeState EXPIRED = LifetimeState.EXPIRED
    private static final AllocationFamily MALLOC = AllocationFamily.MALLOC
    private static final MemoryOrigin HEAP = MemoryOrigin.HEAP

    def "a #kind object carries its characteristics"() {
        when:
        def object = create(kind, address)

        then:
        object.address() == address
        object.origin() == origin
        object.allocationFamily() == family
        object.lifetime() == LIVE
        object.endReason() == null
        object.input() == input
        object.pointerFields().isEmpty()
        object.scalarFields().isEmpty()

        where:
        kind                 | address | origin                 | family                      | input
        "heap-malloc-input"  | 1       | MemoryOrigin.HEAP      | AllocationFamily.MALLOC     | true
        "heap-malloc"        | 2       | MemoryOrigin.HEAP      | AllocationFamily.MALLOC     | false
        "heap-new-scalar"    | 3       | MemoryOrigin.HEAP      | AllocationFamily.NEW_SCALAR | true
        "heap-new-array"     | 4       | MemoryOrigin.HEAP      | AllocationFamily.NEW_ARRAY  | false
        "heap-unknown-family"| 5       | MemoryOrigin.HEAP      | AllocationFamily.UNKNOWN    | false
        "automatic"          | 6       | MemoryOrigin.AUTOMATIC | AllocationFamily.NONE       | false
        "static"             | 7       | MemoryOrigin.STATIC    | AllocationFamily.NONE       | false
        "unknown-origin"     | 8       | MemoryOrigin.UNKNOWN   | AllocationFamily.UNKNOWN    | false
    }

    def "inconsistent characteristics are rejected: #description"() {
        when:
        new MemoryObject(1, origin, family, lifetime, reason, input, [:], [:])

        then:
        thrown(IllegalArgumentException)

        where:
        description                            | origin                  | family                      | lifetime | reason                      | input
        "heap object without heap family"       | HEAP                    | AllocationFamily.NONE       | LIVE     | null                        | false
        "automatic object with family"          | MemoryOrigin.AUTOMATIC | MALLOC                      | LIVE     | null                        | false
        "static object with family"             | MemoryOrigin.STATIC    | AllocationFamily.NEW_SCALAR | LIVE     | null                        | false
        "unknown origin with known family"      | MemoryOrigin.UNKNOWN   | MALLOC                      | LIVE     | null                        | false
        "unknown origin without unknown family" | MemoryOrigin.UNKNOWN   | AllocationFamily.NONE       | LIVE     | null                        | false
        "input object outside the heap"         | MemoryOrigin.AUTOMATIC | AllocationFamily.NONE       | LIVE     | null                        | true
        "input object with unknown family"      | HEAP                    | AllocationFamily.UNKNOWN    | LIVE     | null                        | true
        "live object with an end reason"        | HEAP                    | MALLOC                      | LIVE     | LifetimeEndReason.DEALLOCATED | false
    }

    def "missing characteristics are rejected"() {
        when:
        new MemoryObject(1, null, MALLOC, LIVE, null, false, [:], [:])

        then:
        thrown(NullPointerException)

        when:
        new MemoryObject(1, HEAP, MALLOC, EXPIRED, null, false, [:], [:])

        then:
        thrown(NullPointerException)
    }

    def "fields are stored immutably"() {
        given:
        def pointers = [next: new PointerValue.KnownPtr(2), prev: new PointerValue.NullPtr()]
        def scalars = [key: 5]

        when:
        def object = new MemoryObject(
                1, HEAP, MALLOC, LIVE, null, true, pointers, scalars)
        pointers.next = new PointerValue.KnownPtr(9)
        scalars.key = 9

        then:
        object.pointerFields() == [next: new PointerValue.KnownPtr(2), prev: new PointerValue.NullPtr()]
        object.scalarFields() == [key: 5]

        when:
        object.pointerFields().put("extra", new PointerValue.NullPtr())

        then:
        thrown(UnsupportedOperationException)

        when:
        object.scalarFields().put("extra", 1)

        then:
        thrown(UnsupportedOperationException)
    }

    def "a field update returns a new object and keeps the original"() {
        given:
        def object = MemoryObject.heap(1, MALLOC, true)

        when:
        def withPointer = object.withPointerField("next", new PointerValue.KnownPtr(2))
        def withScalar = withPointer.withScalarField("key", 5)

        then:
        object.pointerFields().isEmpty()
        object.scalarFields().isEmpty()
        withPointer.pointerFields() == [next: new PointerValue.KnownPtr(2)]
        withScalar.pointerFields() == [next: new PointerValue.KnownPtr(2)]
        withScalar.scalarFields() == [key: 5]

        and:
        withScalar.address() == object.address()
        withScalar.origin() == object.origin()
        withScalar.allocationFamily() == object.allocationFamily()
        withScalar.lifetime() == LIVE
        withScalar.input()
    }

    def "replacing a field keeps one value per field"() {
        given:
        def object = MemoryObject.heap(1, MALLOC, true)
                .withPointerField("next", new PointerValue.KnownPtr(2))
                .withPointerField("next", new PointerValue.NullPtr())
                .withScalarField("key", 1)
                .withScalarField("key", 2)

        expect:
        object.pointerFields() == [next: new PointerValue.NullPtr()]
        object.scalarFields() == [key: 2]
    }

    def "every pointer state can be stored in a field"() {
        expect:
        MemoryObject.heap(1, MALLOC, true).withPointerField("next", value).pointerFields()["next"].is(value)

        where:
        value << [
            new PointerValue.NullPtr(),
            new PointerValue.KnownPtr(1),
            new PointerValue.UnknownPtr(),
            new PointerValue.UninitializedPtr()
        ]
    }

    def "expiry with #reason ends the lifetime and preserves everything else"() {
        given:
        def object = MemoryObject.heap(1, MALLOC, true)
                .withPointerField("next", new PointerValue.KnownPtr(1))
                .withScalarField("key", 5)

        when:
        def expired = object.expire(reason)

        then:
        expired.lifetime() == EXPIRED
        expired.endReason() == reason
        expired.address() == object.address()
        expired.origin() == object.origin()
        expired.allocationFamily() == object.allocationFamily()
        expired.input()
        expired.pointerFields() == object.pointerFields()
        expired.scalarFields() == object.scalarFields()

        and:
        object.lifetime() == LIVE
        object.endReason() == null

        where:
        reason << [LifetimeEndReason.DEALLOCATED, LifetimeEndReason.UNKNOWN]
    }

    def "an object ends its lifetime only once"() {
        given:
        def expired = MemoryObject.automatic(1).expire(LifetimeEndReason.SCOPE_EXIT)

        when:
        expired.expire(reason)

        then:
        thrown(IllegalArgumentException)

        where:
        reason << LifetimeEndReason.values()
    }

    def "an expired object cannot be modified"() {
        given:
        def expired = MemoryObject.heap(1, MALLOC, true).expire(LifetimeEndReason.DEALLOCATED)

        when:
        expired.withPointerField("next", new PointerValue.NullPtr())

        then:
        thrown(IllegalArgumentException)

        when:
        expired.withScalarField("key", 1)

        then:
        thrown(IllegalArgumentException)
    }

    def "deallocation applies to #kind objects"() {
        when:
        def object = create(kind, 1).expire(LifetimeEndReason.DEALLOCATED)

        then:
        object.lifetime() == EXPIRED
        object.endReason() == LifetimeEndReason.DEALLOCATED

        where:
        kind << ["heap-malloc-input", "unknown-origin"]
    }

    def "deallocation is rejected for #description objects"() {
        when:
        object.expire(LifetimeEndReason.DEALLOCATED)

        then:
        thrown(IllegalArgumentException)

        where:
        object                     | description
        MemoryObject.automatic(1)  | "automatic"
        MemoryObject.staticObject(1) | "static"
    }

    def "scope exit applies to automatic objects only"() {
        when:
        MemoryObject.automatic(1).expire(LifetimeEndReason.SCOPE_EXIT)

        then:
        noExceptionThrown()

        when:
        object.expire(LifetimeEndReason.SCOPE_EXIT)

        then:
        thrown(IllegalArgumentException)

        where:
        object << [
            MemoryObject.heap(1, MALLOC, true),
            MemoryObject.staticObject(1),
            MemoryObject.unknownOrigin(1)
        ]
    }

    def "objects are identified by address and independent of each other"() {
        given:
        def first = MemoryObject.heap(1, MALLOC, true).withScalarField("key", 1)
        def second = MemoryObject.heap(2, MALLOC, true).withScalarField("key", 1)

        expect:
        first != second
        first.address() != second.address()
        first.withScalarField("key", 3) != first.withScalarField("key", 3).withScalarField("key", 4)

        when:
        def changed = first.withScalarField("key", 2)
        def expiredFirst = first.expire(LifetimeEndReason.DEALLOCATED)

        then:
        changed.scalarFields() == [key: 2]
        first.scalarFields() == [key: 1]
        second.scalarFields() == [key: 1]
        first.lifetime() == LIVE
        expiredFirst.lifetime() == EXPIRED
        second.lifetime() == LIVE
        second.endReason() == null
    }

    private static MemoryObject create(String kind, int address) {
        switch (kind) {
            case "heap-malloc-input": return MemoryObject.heap(address, AllocationFamily.MALLOC, true)
            case "heap-malloc": return MemoryObject.heap(address, AllocationFamily.MALLOC, false)
            case "heap-new-scalar": return MemoryObject.heap(address, AllocationFamily.NEW_SCALAR, true)
            case "heap-new-array": return MemoryObject.heap(address, AllocationFamily.NEW_ARRAY, false)
            case "heap-unknown-family": return MemoryObject.heap(address, AllocationFamily.UNKNOWN, false)
            case "automatic": return MemoryObject.automatic(address)
            case "static": return MemoryObject.staticObject(address)
            case "unknown-origin": return MemoryObject.unknownOrigin(address)
            default: throw new IllegalArgumentException("unknown object kind: " + kind)
        }
    }
}
