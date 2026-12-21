package heapmapper

import heapmapper.mapper.AddressMapper
import heapmapper.model.AllocationFamily
import heapmapper.model.FieldKey
import heapmapper.model.LegacyRepresentationException
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MappingResult
import heapmapper.model.MemoryObject
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import spock.lang.Specification

class MappingResultSpec extends Specification {

    private static final StructureModel NODE = StructureModel.defaultNode()
    private static final AllocationFamily MALLOC = AllocationFamily.MALLOC

    def "legacy arguments build typed heap objects"() {
        given:
        def result = legacy([1: [next: 2], 2: [:]], [1: "allocated", 2: "freed"], [1, 2] as Set,
                [p: 1], [(new FieldKey(2, "key")): 5])

        expect:
        result.objects().keySet() == [1, 2] as Set
        result.object(1).origin() == MemoryOrigin.HEAP
        result.object(1).allocationFamily() == MALLOC
        result.object(1).input()
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
        result.object(1).pointerFields() == [next: new PointerValue.KnownPtr(2)]
        result.object(1).scalarFields().isEmpty()
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(2).endReason() == LifetimeEndReason.DEALLOCATED
        result.object(2).scalarFields() == [key: 5]
        result.variables() == [p: new PointerValue.KnownPtr(1)]
    }

    def "legacy views reproduce the legacy arguments"() {
        given:
        def memory = [1: [next: 2], 2: [:]]
        def env = [p: 1]
        def values = [(new FieldKey(2, "key")): 5]
        def states = [1: "allocated", 2: "freed"]
        def inputs = [1, 2] as Set

        when:
        def result = legacy(memory, states, inputs, env, values)

        then:
        result.memory() == memory
        result.env() == env
        result.values() == values
        result.nodeStates() == states
        result.inputAddresses() == inputs
    }

    def "a legacy pointer to an absent object is preserved for later validation"() {
        given:
        def result = legacy([1: [next: 99]], [1: "allocated"], [1] as Set)

        expect:
        result.memory() == [1: [next: 99]]
        result.object(1).pointerFields() == [next: new PointerValue.KnownPtr(99)]
    }

    def "legacy views are derived from the typed objects"() {
        given:
        def first = MemoryObject.heap(1, MALLOC, true)
                .withPointerField("next", new PointerValue.KnownPtr(2))
                .withPointerField("prev", new PointerValue.NullPtr())
                .withScalarField("key", 5)
        def second = MemoryObject.heap(2, MALLOC, true)
                .withScalarField("key", 7)
                .expire(LifetimeEndReason.DEALLOCATED)
        def result = typed([1: first, 2: second], [
                x: new PointerValue.KnownPtr(2),
                p: new PointerValue.KnownPtr(1),
                n: new PointerValue.NullPtr()])

        expect:
        result.memory() == [1: [next: 2, prev: null], 2: [:]]
        result.env() == [n: null, p: 1, x: 2]
        result.values() == [(new FieldKey(1, "key")): 5, (new FieldKey(2, "key")): 7]
        result.nodeStates() == [1: "allocated", 2: "freed"]
        result.inputAddresses() == [1, 2] as Set
        result.pointerLinks() == [1: [next: 2, prev: null], 2: [:]]
        result.numericValues() == [1: [key: 5], 2: [key: 7]]
        result.object(2).endReason() == LifetimeEndReason.DEALLOCATED
        result.object(9) == null
    }

    def "root projections include input objects only"() {
        given:
        def result = typed([
                1: MemoryObject.heap(1, MALLOC, true)
                        .withPointerField("next", new PointerValue.KnownPtr(2))
                        .withScalarField("key", 1),
                2: MemoryObject.heap(2, MALLOC, false).withScalarField("key", 2)],
                [p: new PointerValue.KnownPtr(1)])

        expect:
        result.inputAddresses() == [1] as Set
        result.pointerLinks() == [1: [next: 2]]
        result.numericValues() == [1: [key: 1]]
        result.values().size() == 2
        result.memory().keySet() == [1, 2] as Set
    }

    def "typed and legacy views are unmodifiable"() {
        given:
        def result = typed([1: MemoryObject.heap(1, MALLOC, true)],
                [p: new PointerValue.KnownPtr(1)])

        when:
        result.objects().put(2, MemoryObject.heap(2, MALLOC, true))

        then:
        thrown(UnsupportedOperationException)

        when:
        result.variables().put("q", new PointerValue.NullPtr())

        then:
        thrown(UnsupportedOperationException)

        when:
        result.memory().get(1).put("next", 2)

        then:
        thrown(UnsupportedOperationException)

        when:
        result.nodeStates().put(2, "allocated")

        then:
        thrown(UnsupportedOperationException)
    }

    def "an unknown pointer is an absent entry in the legacy view and stays unknown in the typed one"() {
        given:
        def object = MemoryObject.heap(1, MALLOC, true)
                .withPointerField("next", new PointerValue.UnknownPtr())
                .withPointerField("prev", new PointerValue.NullPtr())
        def result = typed([1: object], [
                p: new PointerValue.UnknownPtr(),
                n: new PointerValue.NullPtr()])

        expect:
        result.env() == [n: null]
        !result.env().containsKey("p")
        result.memory() == [1: [prev: null]]
        !result.memory().get(1).containsKey("next")
        result.pointerLinks() == [1: [prev: null]]
        result.inputAddresses() == [1] as Set
        result.variables()["p"] instanceof PointerValue.UnknownPtr
        result.object(1).pointerFields()["next"] instanceof PointerValue.UnknownPtr
    }

    def "the legacy view of a mapper result is unchanged by declarations of unknown pointers"() {
        given:
        def legacy = new AddressMapper().processPath([con("p != NULL"), con("q == NULL")])
        def declared = new AddressMapper().processPath([
                new PathOperation.Declare("u", new PointerValue.UnknownPtr()),
                con("p != NULL"), con("q == NULL")])

        expect:
        legacy.env() == declared.env()
        declared.env() == [p: 1, q: null]
        declared.variables()["u"] instanceof PointerValue.UnknownPtr
        !declared.variables().containsKey("nevermentioned")
        legacy.objects().keySet() == declared.objects().keySet()
    }

    def "the input structure is the live entry state of the input objects"() {
        given:
        def expired = MemoryObject.heap(1, MALLOC, true)
                .withPointerField("next", new PointerValue.KnownPtr(2))
                .withScalarField("key", 5)
                .expire(LifetimeEndReason.DEALLOCATED)
        def result = typed([
                1: expired,
                2: MemoryObject.heap(2, MALLOC, true),
                3: MemoryObject.heap(3, MALLOC, false)], [:])

        expect:
        result.inputStructure().keySet() == [1, 2] as Set
        result.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        result.inputStructure().get(1).endReason() == null
        result.inputStructure().get(1).address() == 1
        result.inputStructure().get(1).input()
        result.inputStructure().get(1).pointerFields() == [next: new PointerValue.KnownPtr(2)]
        result.inputStructure().get(1).scalarFields() == [key: 5]
        result.inputStructure().get(2).is(result.object(2))
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED

        when:
        result.inputStructure().put(4, MemoryObject.heap(4, MALLOC, true))

        then:
        thrown(UnsupportedOperationException)
    }

    def "legacy views refuse an uninitialized pointer instead of losing it"() {
        given:
        def object = MemoryObject.heap(1, MALLOC, true)
                .withPointerField("next", new PointerValue.UninitializedPtr())
        def result = typed([1: object], [
                p: new PointerValue.KnownPtr(1),
                q: new PointerValue.UninitializedPtr()])

        expect:
        result.objects().size() == 1
        result.object(1).pointerFields()["next"] == new PointerValue.UninitializedPtr()
        result.variables()["q"] == new PointerValue.UninitializedPtr()

        when:
        result.env()

        then:
        def error = thrown(LegacyRepresentationException)
        error instanceof IllegalArgumentException
        error.message.contains("uninitialized pointer")

        when:
        result.memory()

        then:
        thrown(LegacyRepresentationException)

        when:
        result.pointerLinks()

        then:
        thrown(LegacyRepresentationException)
    }

    def "an object stored under a different pseudo-address is rejected"() {
        when:
        typed([1: MemoryObject.heap(2, MALLOC, true)])

        then:
        thrown(IllegalArgumentException)
    }

    def "inconsistent legacy arguments are rejected: #description"() {
        when:
        legacy(memory, states, inputs, env, values)

        then:
        thrown(IllegalArgumentException)

        where:
        description                                | memory           | states                           | inputs         | env    | values
        "states name an object absent from memory"  | [1: [:]]         | [1: "allocated", 2: "allocated"] | [1] as Set     | [p: 1] | [:]
        "memory names an object absent from states" | [1: [:], 2: [:]] | [1: "allocated"]                 | [1] as Set     | [p: 1] | [:]
        "unknown legacy node state"                 | [1: [:]]         | [1: "live"]                      | [1] as Set     | [p: 1] | [:]
        "input address without an object"           | [1: [:]]         | [1: "allocated"]                 | [1, 9] as Set  | [p: 1] | [:]
        "scalar value of an unknown object"         | [1: [:]]         | [1: "allocated"]                 | [1] as Set     | [:]    | [(new FieldKey(9, "key")): 5]
    }

    def "a legacy scalar value without a number is rejected"() {
        when:
        legacy([1: [:]], [1: "allocated"], [1] as Set, [p: 1], [(new FieldKey(1, "key")): null])

        then:
        thrown(NullPointerException)
    }

    def "a violation result still requires a violation kind"() {
        when:
        new MappingResult([:], [:], [], "inspect", "p", NODE, ResultStatus.VIOLATION, null, "", 0)

        then:
        thrown(IllegalArgumentException)
    }

    def "the stored input structure does not depend on the current object state"() {
        given:
        def entry = MemoryObject.heap(1, MALLOC, true)
                .withScalarField("key", 1)
                .withPointerField("next", new PointerValue.NullPtr())
        def current = MemoryObject.heap(1, MALLOC, true)
                .withScalarField("key", 2)
                .withPointerField("next", new PointerValue.KnownPtr(3))
        def loose = MemoryObject.heap(3, MALLOC, false).withScalarField("key", 9)
        def result = new MappingResult(
                [1: current, 3: loose], [1: entry], [:], [], "inspect", "p", NODE,
                ResultStatus.SAFE, null, "", null)

        expect:
        result.inputStructure().get(1).is(entry)
        result.object(1).is(current)
        result.inputStructure().get(1).scalarFields() == [key: 1]
        result.inputStructure().get(1).pointerFields() == [next: new PointerValue.NullPtr()]
        result.object(1).scalarFields() == [key: 2]
        result.object(1).pointerFields() == [next: new PointerValue.KnownPtr(3)]
        result.memory() == [1: [next: null], 3: [:]]
        result.values() == [(new FieldKey(1, "key")): 1, (new FieldKey(3, "key")): 9]
        result.numericValues() == [1: [key: 1]]
        result.pointerLinks() == [1: [next: null]]
        result.nodeStates() == [1: "allocated", 3: "allocated"]
    }

    def "an input structure that #description is rejected"() {
        when:
        new MappingResult(
                [1: CURRENT, 3: LOOSE], entry, [:], [], "inspect", "p", NODE,
                ResultStatus.SAFE, null, "", null)

        then:
        thrown(IllegalArgumentException)

        where:
        description                            | entry
        "omits an input object"                | [:]
        "also describes a non-input object"    | [1: CURRENT, 3: LOOSE]
        "gives an expired entry state"         | [1: CURRENT.expire(LifetimeEndReason.DEALLOCATED)]
        "changes the origin of the object"     | [1: MemoryObject.automatic(1)]
        "marks the entry state as non-input"   | [1: MemoryObject.heap(1, MALLOC, false)]
        "belongs to another address"           | [2: CURRENT]
    }

    def "input structure collections are independent of their sources and unmodifiable"() {
        given:
        def pointers = [next: new PointerValue.NullPtr()]
        def scalars = [key: 1]
        def entry = new MemoryObject(
                1, MemoryOrigin.HEAP, MALLOC, LifetimeState.LIVE, null, true, pointers, scalars)
        def result = new MappingResult(
                [1: entry], [1: entry], [:], [], "inspect", "p", NODE,
                ResultStatus.SAFE, null, "", null)

        when:
        pointers.next = new PointerValue.KnownPtr(7)
        scalars.key = 7

        then:
        result.inputStructure().get(1).pointerFields() == [next: new PointerValue.NullPtr()]
        result.inputStructure().get(1).scalarFields() == [key: 1]

        when:
        result.inputStructure().put(9, MemoryObject.heap(9, MALLOC, true))

        then:
        thrown(UnsupportedOperationException)

        when:
        result.inputStructure().get(1).pointerFields().put("prev", new PointerValue.NullPtr())

        then:
        thrown(UnsupportedOperationException)
    }

    private static final def CURRENT = MemoryObject.heap(1, MALLOC, true).withScalarField("key", 2)
    private static final def LOOSE = MemoryObject.heap(3, MALLOC, false)

    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }

    private static MappingResult legacy(
            Map memory, Map states, Set inputs, Map env = [p: 1], Map values = [:]) {
        new MappingResult(memory, env, values, states, inputs, [], "inspect", "p",
                NODE, ResultStatus.SAFE, null, "", null)
    }

    private static MappingResult typed(Map objects, Map variables = [:]) {
        new MappingResult(objects, variables, [], "inspect", "p",
                NODE, ResultStatus.SAFE, null, "", null)
    }
}
