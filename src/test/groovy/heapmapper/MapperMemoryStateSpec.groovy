package heapmapper

import heapmapper.model.AllocationFamily
import heapmapper.model.FieldKey
import heapmapper.model.InfeasiblePathException
import heapmapper.model.LegacyRepresentationException
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MemoryObject
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import heapmapper.mapper.AddressMapper
import spock.lang.Specification

class MapperMemoryStateSpec extends Specification {

    private static final def KNOWN_1 = new PointerValue.KnownPtr(1)
    private static final def KNOWN_2 = new PointerValue.KnownPtr(2)

    def "objects of a linked-list shape are typed heap input objects"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), asgn("x", "p.next"), con("x.key == 5")])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2] as Set
        result.object(1).address() == 1
        result.object(1).origin() == MemoryOrigin.HEAP
        result.object(1).allocationFamily() == AllocationFamily.MALLOC
        result.object(1).input()
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
        result.object(1).pointerFields() == [next: KNOWN_2]
        result.object(1).scalarFields().isEmpty()
        result.object(2).input()
        result.object(2).lifetime() == LifetimeState.LIVE
        result.object(2).pointerFields().isEmpty()
        result.object(2).scalarFields() == [key: 5]
        result.variables() == [p: KNOWN_1, x: KNOWN_2]
        result.object(9) == null
    }

    def "pseudo-addresses are unique within one mapping and never reused"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), con("q != NULL"), asgn("x", "p.next"), asgn("y", "q.next"),
                fre("p"), fre("x"), mal("m"), con("z != NULL")])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2, 3, 4, 5, 6] as Set
        result.objects().size() == 6
        result.inputAddresses() == [1, 2, 3, 4, 6] as Set
        result.variables() == [p: KNOWN_1, q: KNOWN_2, x: new PointerValue.KnownPtr(3),
                               y: new PointerValue.KnownPtr(4), m: new PointerValue.KnownPtr(5),
                               z: new PointerValue.KnownPtr(6)]

        and:
        new AddressMapper().processPath([con("p != NULL")]).object(1) != null
    }

    def "free ends the lifetime of the referenced object only"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), con("q != NULL"), con("q.key == 7"), asgn("x", "p.next"),
                fre("p"), fre("x")])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED
        result.object(3).lifetime() == LifetimeState.EXPIRED
        result.object(3).endReason() == LifetimeEndReason.DEALLOCATED
        result.object(1).address() == 1
        result.object(1).input()
        result.object(1).pointerFields() == [next: new PointerValue.KnownPtr(3)]

        and:
        result.object(2).lifetime() == LifetimeState.LIVE
        result.object(2).endReason() == null
        result.object(2).scalarFields() == [key: 7]
        result.nodeStates() == [1: "freed", 2: "allocated", 3: "freed"]
    }

    def "malloc creates a heap object outside the input structure"() {
        when:
        def result = new AddressMapper().processPath([mal("q"), der("q.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1] as Set
        result.object(1).origin() == MemoryOrigin.HEAP
        result.object(1).allocationFamily() == AllocationFamily.MALLOC
        !result.object(1).input()
        result.object(1).lifetime() == LifetimeState.LIVE
        result.inputAddresses().isEmpty()
    }

    def "#description is reported for an expired object"() {
        when:
        def result = new AddressMapper().processPath(operations)

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == kind
        result.terminalOperationIndex() == index
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED
        result.object(1).address() == 1
        result.nodeStates()[1] == "freed"

        where:
        description      | operations                                     | kind                        | index
        "use after free"  | [con("p != NULL"), fre("p"), der("p.key")]    | ViolationKind.USE_AFTER_FREE | 2
        "double free"     | [con("p != NULL"), fre("p"), fre("p")]        | ViolationKind.DOUBLE_FREE    | 2
    }

    def "legacy views are derived from the typed objects"() {
        given:
        def result = new AddressMapper().processPath([
                con("p != NULL"), asgn("x", "p.next"), con("x.key == 5"),
                new PathOperation.Free("x"), der("p.key")])

        expect:
        result.memory() == [1: [next: 2], 2: [:]]
        result.env() == [p: 1, x: 2]
        result.values() == [(new FieldKey(2, "key")): 5]
        result.nodeStates() == [1: "allocated", 2: "freed"]
        result.inputAddresses() == [1, 2] as Set
        result.pointerLinks() == [1: [next: 2], 2: [:]]
        result.numericValues() == [2: [key: 5]]
        result.constraints() == ["p != NULL", "x.key == 5"]
    }

    def "the returned state is an immutable snapshot"() {
        given:
        def result = new AddressMapper().processPath([con("p != NULL"), asgn("x", "p.next")])

        when:
        result.objects().put(3, MemoryObject.heap(3, AllocationFamily.MALLOC, true))

        then:
        thrown(UnsupportedOperationException)

        when:
        result.object(1).withPointerField("next", new PointerValue.NullPtr())

        then:
        result.object(1).pointerFields() == [next: KNOWN_2]
        result.object(1).lifetime() == LifetimeState.LIVE
    }

    def "the input structure keeps the entry state of input objects"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), asgn("x", "p.next"), con("x.key == 5"), mal("m"), fre("x")])

        then:
        result.inputStructure().keySet() == [1, 2] as Set
        result.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        result.inputStructure().get(1).endReason() == null
        result.inputStructure().get(1).pointerFields() == [next: KNOWN_2]
        result.inputStructure().get(2).lifetime() == LifetimeState.LIVE
        result.inputStructure().get(2).endReason() == null
        result.inputStructure().get(2).pointerFields().isEmpty()
        result.inputStructure().get(2).scalarFields() == [key: 5]
        result.object(2).lifetime() == LifetimeState.EXPIRED
        !result.inputStructure().containsKey(3)

        when:
        result.inputStructure().put(9, MemoryObject.heap(9, AllocationFamily.MALLOC, true))

        then:
        thrown(UnsupportedOperationException)
    }

    def "results already returned do not change when the mapper continues"() {
        given:
        def mapper = new AddressMapper()

        when:
        def first = mapper.processPath([con("p != NULL"), asgn("x", "p.next")])
        def second = mapper.processPath([fre("p")])
        def third = mapper.processPath([con("y != NULL"), con("y != x")])

        then:
        first.object(1).lifetime() == LifetimeState.LIVE
        first.object(1).endReason() == null
        first.objects().keySet() == [1, 2] as Set
        first.inputStructure().keySet() == [1, 2] as Set
        first.variables() == [p: KNOWN_1, x: KNOWN_2]

        and:
        second.object(1).lifetime() == LifetimeState.EXPIRED
        second.object(1).endReason() == LifetimeEndReason.DEALLOCATED
        second.object(2).lifetime() == LifetimeState.LIVE
        second.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        second.inputStructure().get(1).pointerFields() == [next: KNOWN_2]
        second.inputStructure().keySet() == [1, 2] as Set
        second.nodeStates() == [1: "freed", 2: "allocated"]

        and:
        third.objects().keySet() == [1, 2, 3] as Set
        third.object(3).input()
        third.inputStructure().keySet() == [1, 2, 3] as Set

        and:
        first.object(1).lifetime() == LifetimeState.LIVE
        first.objects().keySet() == [1, 2] as Set
        first.nodeStates() == [1: "allocated", 2: "allocated"]
    }

    def "an uninitialized pointer is distinct from NULL and from an unknown pointer"() {
        when:
        def result = new AddressMapper().processPath(
                [uninitialized("q"), con("p != NULL")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables()["q"] instanceof PointerValue.UninitializedPtr
        result.variables()["q"] != new PointerValue.NullPtr()
        result.variables()["q"] != new PointerValue.UnknownPtr()
        result.variables()["p"] == KNOWN_1
        result.objects().keySet() == [1] as Set

        and:
        def nullResult = new AddressMapper().processPath(
                [uninitialized("q"), con("r == NULL")])
        nullResult.variables()["r"] == new PointerValue.NullPtr()
        nullResult.variables()["q"] instanceof PointerValue.UninitializedPtr
        nullResult.objects().isEmpty()
    }

    def "using an uninitialized pointer as #description is a violation"() {
        when:
        def result = new AddressMapper().processPath([uninitialized("q")] + operations)

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.UNINITIALIZED_POINTER_USE
        result.terminalOperationIndex() == index
        result.diagnostic() == "use of uninitialized pointer q"
        result.variables()["q"] instanceof PointerValue.UninitializedPtr
        result.inputAddresses().size() == objects
        result.objects().values().every { it.lifetime() == LifetimeState.LIVE }

        where:
        description                       | operations                               | index | objects
        "a dereferenced pointer"          | [der("q.key")]                           | 1     | 0
        "a free argument"                 | [fre("q")]                               | 1     | 0
        "an operand of a NULL comparison" | [con("q != NULL")]                       | 1     | 0
        "an operand of a comparison"      | [con("p != NULL"), con("q == p")]        | 2     | 1
        "an assignment source"            | [con("p != NULL"), asgn("x", "q")]       | 2     | 1
        "a value stored into a field"     | [con("p != NULL"), asgn("p.next", "q")]  | 2     | 1
        "a base of a numeric constraint"  | [con("q.key == 5")]                      | 1     | 0
    }

    def "an uninitialized pointer is never turned into an object"() {
        when:
        def result = new AddressMapper().processPath(
                [uninitialized("q"), con("p != NULL"), fre("q")])

        then:
        result.status() == ResultStatus.VIOLATION
        result.objects().keySet() == [1] as Set
        result.inputAddresses() == [1] as Set
        result.object(1).lifetime() == LifetimeState.LIVE
        result.constraints() == ["p != NULL"]
    }

    def "an assignment initializes an uninitialized pointer"() {
        when:
        def result = new AddressMapper().processPath(
                [uninitialized("q"), con("p != NULL"), asgn("q", "p"), der("q.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables()["q"] == KNOWN_1
        result.variables().values().every { !(it instanceof PointerValue.UninitializedPtr) }
        result.env() == [p: 1, q: 1]
        result.objects().keySet() == [1] as Set
    }

    def "an initialized former uninitialized pointer follows the ordinary rules"() {
        when:
        def aliased = new AddressMapper().processPath(
                [uninitialized("q"), con("p != NULL"), asgn("q", "p"), con("q == p"), der("q.key")])
        new AddressMapper().processPath(
                [uninitialized("q"), con("p != NULL"), asgn("q", "p"), con("q != p")])

        then:
        aliased.status() == ResultStatus.SAFE
        aliased.inputAddresses() == [1] as Set
        thrown(InfeasiblePathException)
    }

    def "legacy views refuse a result that still holds an uninitialized pointer"() {
        given:
        def result = new AddressMapper().processPath([uninitialized("q"), con("p != NULL")])

        when:
        result.env()

        then:
        def error = thrown(LegacyRepresentationException)
        error instanceof IllegalArgumentException

        when:
        new heapmapper.codegen.CCodeGenerator().generate(result)

        then:
        thrown(LegacyRepresentationException)
    }

    def "the input structure keeps the first written values while variables and lifetimes change"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), asgn("x", "p.next"), con("p.key == 1"), con("x.key == 2"),
                fre("x"), asgn("x", "NULL"), con("p.next != NULL")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: KNOWN_1, x: new PointerValue.NullPtr()]
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(2).endReason() == LifetimeEndReason.DEALLOCATED

        and:
        result.inputStructure().keySet() == [1, 2] as Set
        result.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        result.inputStructure().get(1).pointerFields() == [next: KNOWN_2]
        result.inputStructure().get(1).scalarFields() == [key: 1]
        result.inputStructure().get(2).lifetime() == LifetimeState.LIVE
        result.inputStructure().get(2).endReason() == null
        result.inputStructure().get(2).scalarFields() == [key: 2]

        and:
        result.memory() == [1: [next: 2], 2: [:]]
        result.values() == [(new FieldKey(1, "key")): 1, (new FieldKey(2, "key")): 2]
        result.nodeStates() == [1: "allocated", 2: "freed"]
    }

    def "a field written later is part of the input structure but not of an earlier result"() {
        given:
        def mapper = new AddressMapper()

        when:
        def before = mapper.processPath([con("p != NULL")])
        def after = mapper.processPath([asgn("x", "p.next"), con("p.key == 3")])

        then:
        before.inputStructure().get(1).pointerFields().isEmpty()
        before.inputStructure().get(1).scalarFields().isEmpty()
        after.inputStructure().get(1).pointerFields() == [next: KNOWN_2]
        after.inputStructure().get(1).scalarFields() == [key: 3]
        after.memory() == [1: [next: 2], 2: [:]]
        after.inputStructure().keySet() == [1, 2] as Set
    }

    private static PathOperation uninitialized(String variable) {
        new PathOperation.Declare(variable, new PointerValue.UninitializedPtr())
    }
    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation fre(String variable) { new PathOperation.Free(variable) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
    private static PathOperation mal(String variable) { new PathOperation.Malloc(variable) }
}
