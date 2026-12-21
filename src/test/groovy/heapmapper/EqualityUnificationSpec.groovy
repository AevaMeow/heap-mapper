package heapmapper

import heapmapper.mapper.AddressMapper
import heapmapper.model.InfeasiblePathException
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.UnsupportedMergeException
import heapmapper.model.ViolationKind
import spock.lang.Specification

class EqualityUnificationSpec extends Specification {

    private static final def KNOWN_1 = new PointerValue.KnownPtr(1)
    private static final def KNOWN_2 = new PointerValue.KnownPtr(2)

    def "compatible equality constraints #description"() {
        when:
        def result = new AddressMapper().processPath(operations)

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == expectedVariables
        result.objects().keySet() == expectedObjects as Set
        result.inputAddresses() == expectedObjects as Set
        result.inputStructure().keySet() == expectedObjects as Set
        result.objects().values().every { it.lifetime() == LifetimeState.LIVE }

        where:
        description                                       | operations                                                   | expectedVariables                                | expectedObjects
        "share one object for two non-null pointers"       | [nn("p"), nn("q"), con("p == q")]                           | [p: KNOWN_1, q: KNOWN_1]                         | [1]
        "share one object in the reversed order"           | [nn("p"), nn("q"), con("q == p")]                           | [p: KNOWN_1, q: KNOWN_1]                         | [1]
        "share one object along a chain of equalities"     | [nn("p"), nn("q"), nn("r"), con("p == q"), con("q == r")]   | [p: KNOWN_1, q: KNOWN_1, r: KNOWN_1]              | [1]
        "merge a loose pointer into an object with fields" | [nn("p"), nn("q"), con("p.key == 5"), con("q == p")]       | [p: KNOWN_1, q: KNOWN_1]                         | [1]
        "keep the other objects distinct after a merge"    | [nn("p"), nn("q"), con("p != q"), nn("r"), con("r == p")]  | [p: KNOWN_1, q: KNOWN_2, r: KNOWN_1]              | [1, 2]
        "keep a recorded inequality after a merge"         | [nn("p"), nn("q"), nn("r"), con("p != r"), con("q == r")]  | [p: KNOWN_1, q: KNOWN_2, r: KNOWN_2]              | [1, 2]
    }

    def "a loose pointer is merged into an object that is already referenced from a field"() {
        when:
        def result = new AddressMapper().processPath([
                nn("x"), asgn("y", "p.next"), con("x == p.next")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: KNOWN_2, y: new PointerValue.KnownPtr(3), x: new PointerValue.KnownPtr(3)]
        result.objects().keySet() == [2, 3] as Set
        result.object(2).pointerFields() == [next: new PointerValue.KnownPtr(3)]
        result.memory() == [2: [next: 3], 3: [:]]
    }

    def "a merged object keeps the expired lifetime of the object it equals"() {
        when:
        def result = new AddressMapper().processPath([
                nn("p"), nn("q"), fre("p"), con("q == p"), der("q.key")])

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.USE_AFTER_FREE
        result.terminalOperationIndex() == 4
        result.variables() == [p: KNOWN_1, q: KNOWN_1]
        result.objects().keySet() == [1] as Set
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED
    }

    def "a merged object leaves the input structure when it equals a non-input object"() {
        when:
        def result = new AddressMapper().processPath([
                nn("x"), mal("m"), con("x == m")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [x: KNOWN_2, m: KNOWN_2]
        !result.object(2).input()
        result.inputStructure().isEmpty()
    }

    def "a conflict between #description stays infeasible"() {
        when:
        new AddressMapper().processPath(operations)

        then:
        def error = thrown(InfeasiblePathException)
        error.message.contains(expectedMessage)

        where:
        description                               | operations                                                          | expectedMessage
        "NULL and a non-null pointer"              | [con("q == NULL"), nn("p"), con("p == q")]                          | "conflicting pointer equality"
        "objects with different scalar facts"      | [nn("p"), nn("q"), con("p.key == 1"), con("q.key == 2"), con("p == q")] | "conflicting pointer equality"
        "NULL and an object in the same field"     | [nn("p"), con("p.next == NULL"), nn("q"), con("q.next != NULL"), con("p == q")] | "conflicting pointer equality"
        "an established inequality"                | [nn("p"), nn("q"), con("p != q"), con("p == q")]                    | "conflicting pointer equality"
        "an inequality through a merged variable"  | [nn("p"), nn("q"), nn("r"), con("p != r"), con("q == r"), con("p == q")] | "conflicting pointer inequality"
    }

    def "an equality that needs a merge of two established objects is reported as unsupported, not infeasible"() {
        when:
        new AddressMapper().processPath([nn("p"), asgn("x", "p.next"), con("x == p")])

        then:
        def error = thrown(UnsupportedMergeException)
        error instanceof IllegalArgumentException
        error.operationIndex() == 2
        error.firstAddress() == 1
        error.secondAddress() == 2
        error.message.contains("not supported")
    }

    private static PathOperation nn(String variable) { new PathOperation.Constraint(variable + " != NULL") }
    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation fre(String variable) { new PathOperation.Free(variable) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
    private static PathOperation mal(String variable) { new PathOperation.Malloc(variable) }
}
