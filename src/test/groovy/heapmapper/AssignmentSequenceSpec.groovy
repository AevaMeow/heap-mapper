package heapmapper

import heapmapper.mapper.AddressMapper
import heapmapper.model.InfeasiblePathException
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import spock.lang.Specification

class AssignmentSequenceSpec extends Specification {

    private static final def KNOWN_1 = new PointerValue.KnownPtr(1)
    private static final def KNOWN_2 = new PointerValue.KnownPtr(2)
    private static final def NULL = new PointerValue.NullPtr()

    def "reassigning one alias leaves the other variable unchanged"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), con("q == p"), asgn("q", "NULL"), der("p.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: KNOWN_1, q: NULL]
        result.env() == [p: 1, q: null]
        result.objects().keySet() == [1] as Set
        result.object(1).lifetime() == LifetimeState.LIVE
    }

    def "reassigning an alias does not revive the freed object"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), con("q == p"), fre("p"), asgn("q", "NULL"), der("p.key")])

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.USE_AFTER_FREE
        result.terminalOperationIndex() == 4
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED
    }

    def "an assignment replaces a value established by an earlier constraint"() {
        when:
        def result = new AddressMapper().processPath([
                con("x == NULL"), con("p != NULL"), asgn("x", "p"), con("x != NULL"), der("x.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [x: KNOWN_1, p: KNOWN_1]
        result.objects().keySet() == [1] as Set
    }

    def "repeated assignments keep the last value and every earlier object"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), con("q != NULL"), con("p != q"),
                asgn("x", "p"), asgn("x", "q"), der("x.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: KNOWN_1, q: KNOWN_2, x: KNOWN_2]
        result.objects().keySet() == [1, 2] as Set
        result.objects().values().every { it.lifetime() == LifetimeState.LIVE }
        result.inputAddresses() == [1, 2] as Set
    }

    def "the remaining members of an alias group stay equal after a reassignment"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), con("q == p"), con("r == q"), asgn("q", "NULL"), con("r == p")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: KNOWN_1, q: NULL, r: KNOWN_1]
    }

    def "an infeasible equality of the remaining aliases is still detected"() {
        when:
        new AddressMapper().processPath([
                con("p != NULL"), con("q == p"), con("r == q"), asgn("q", "NULL"), con("r == NULL")])

        then:
        thrown(InfeasiblePathException)
    }

    def "reassignment drops the inequalities of the assigned variable only"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), con("q != NULL"), con("p != q"),
                asgn("x", "p"), con("x != q"), asgn("x", "q"), con("x == q")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: KNOWN_1, q: KNOWN_2, x: KNOWN_2]

        when:
        new AddressMapper().processPath([
                con("p != NULL"), con("q != NULL"), con("p != q"),
                asgn("x", "p"), asgn("x", "q"), con("p == q")])

        then:
        thrown(InfeasiblePathException)
    }

    def "a constraint after an assignment still detects a conflict"() {
        when:
        new AddressMapper().processPath([
                con("p != NULL"), asgn("x", "p"), asgn("x", "NULL"), con("x != NULL")])

        then:
        thrown(InfeasiblePathException)
    }

    def "allocation assigns the variable like an assignment"() {
        when:
        def result = new AddressMapper().processPath([con("x == NULL"), mal("x"), der("x.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [x: KNOWN_1]
        !result.object(1).input()
        result.object(1).lifetime() == LifetimeState.LIVE
    }

    def "each result of a mapper reused across assignments reflects its own point"() {
        given:
        def mapper = new AddressMapper()

        when:
        def first = mapper.processPath([con("p != NULL"), con("q != NULL"), asgn("x", "p")])
        def second = mapper.processPath([asgn("x", "q")])

        then:
        first.variables()["x"] == KNOWN_1
        second.variables()["x"] == KNOWN_2
        first.variables()["x"] == KNOWN_1
        first.objects() == second.objects()
    }

    def "sequential assignments replace the declared state of a local pointer"() {
        when:
        def result = new AddressMapper().processPath([
                dec("x"), asgn("x", "p.next"), asgn("x", "p"), der("x.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: KNOWN_1, x: KNOWN_1]
        result.object(1).pointerFields()["next"] == KNOWN_2
    }

    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation dec(String variable) {
        new PathOperation.Declare(variable, new PointerValue.UninitializedPtr())
    }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation fre(String variable) { new PathOperation.Free(variable) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
    private static PathOperation mal(String variable) { new PathOperation.Malloc(variable) }
}
