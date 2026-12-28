package heapmapper

import heapmapper.extractor.OperationPhase
import heapmapper.mapper.AddressMapper
import heapmapper.model.AllocationFamily
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PathViolationException
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import heapmapper.reachability.ReachabilityAnalyzer
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION

class ObjectLifetimeSpec extends Specification {

    private static final OperationPhase INITIAL = INITIAL_STATE_CONSTRAINT
    private static final OperationPhase RUNTIME = RUNTIME_PATH_OPERATION
    private static final OperationPhase TARGET = TARGET_OPERATION
    private static final PathOperation ENTER = new PathOperation.EnterScope()
    private static final PathOperation LEAVE = new PathOperation.LeaveScope()
    private static final MemoryOrigin AUTOMATIC = MemoryOrigin.AUTOMATIC
    private static final MemoryOrigin STATIC = MemoryOrigin.STATIC
    private static final MemoryOrigin UNKNOWN = MemoryOrigin.UNKNOWN
    private static final def UNINITIALIZED = new PointerValue.UninitializedPtr()
    private static final def NULL = new PointerValue.NullPtr()
    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)
    private static final def AT_3 = new PointerValue.KnownPtr(3)

    def "an object created by #description is a #origin object with matching characteristics"() {
        when:
        def result = map(operations)

        then:
        result.status() == ResultStatus.SAFE
        result.objects().size() == 1
        def object = result.object(1)
        object.address() == 1
        object.origin() == origin
        object.allocationFamily() == family
        object.lifetime() == LifetimeState.LIVE
        object.endReason() == null
        !object.input()
        object.pointerFields() == pointerFields
        object.scalarFields().isEmpty()
        result.variables()[variable] == AT_1
        result.inputStructure().isEmpty()
        result.inputAddresses().isEmpty()

        where:
        description                        | operations                     | variable | origin              | family                   | pointerFields
        "malloc"                           | [mal("m")]                     | "m"      | MemoryOrigin.HEAP   | AllocationFamily.MALLOC  | [:]
        "an automatic declaration"         | [addrOf("local", AUTOMATIC)]   | "local"  | AUTOMATIC           | AllocationFamily.NONE    | [next: UNINITIALIZED]
        "a static declaration"             | [addrOf("cache", STATIC)]      | "cache"  | STATIC              | AllocationFamily.NONE    | [:]
        "a declaration of unknown origin"  | [addrOf("ext", UNKNOWN)]       | "ext"    | UNKNOWN             | AllocationFamily.UNKNOWN | [:]
    }

    def "an object declaration rejects #description"() {
        when:
        new PathOperation.AddrOf(variable, origin)

        then:
        thrown(IllegalArgumentException)

        where:
        description                | variable | origin
        "a heap origin"            | "local"  | MemoryOrigin.HEAP
        "the name NULL"            | "NULL"   | AUTOMATIC
        "an invalid variable name" | "a b"    | AUTOMATIC
    }

    def "an object declaration without an origin is rejected"() {
        when:
        new PathOperation.AddrOf("local", null)

        then:
        thrown(NullPointerException)
    }

    def "leaving a scope ends the lifetime of its automatic objects and keeps their identity"() {
        when:
        def result = map([
                con("p != NULL"), ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"), LEAVE, der("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2] as Set
        result.object(2).address() == 2
        result.object(2).origin() == AUTOMATIC
        result.object(2).allocationFamily() == AllocationFamily.NONE
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        !result.object(2).input()
        result.object(2).pointerFields() == [next: UNINITIALIZED]
        result.variables() == [p: AT_1, x: AT_2]
        !result.variables().containsKey("local")
        result.object(1).lifetime() == LifetimeState.LIVE
        result.inputStructure().keySet() == [1] as Set
        result.nodeStates() == [1: "allocated", 2: "freed"]
    }

    def "nested scopes end from the inside out and earlier results do not change"() {
        given:
        def mapper = new AddressMapper()

        when:
        def outer = mapper.processPath([addrOf("function", AUTOMATIC), ENTER, addrOf("outer", AUTOMATIC)])
        def inner = mapper.processPath([ENTER, addrOf("inner", AUTOMATIC)])
        def leftInner = mapper.processPath([LEAVE])
        def leftOuter = mapper.processPath([LEAVE])

        then:
        outer.object(1).lifetime() == LifetimeState.LIVE
        outer.object(1).endReason() == null
        outer.variables().keySet() == ["function", "outer"] as Set
        inner.objects().keySet() == [1, 2, 3] as Set
        inner.object(1).lifetime() == LifetimeState.LIVE
        inner.object(2).lifetime() == LifetimeState.LIVE
        inner.object(3).lifetime() == LifetimeState.LIVE
        inner.variables().keySet() == ["function", "outer", "inner"] as Set

        and:
        leftInner.object(1).lifetime() == LifetimeState.LIVE
        leftInner.object(2).lifetime() == LifetimeState.LIVE
        leftInner.object(3).lifetime() == LifetimeState.EXPIRED
        leftInner.object(3).endReason() == LifetimeEndReason.SCOPE_EXIT
        leftInner.variables().keySet() == ["function", "outer"] as Set
        leftOuter.object(1).lifetime() == LifetimeState.LIVE
        leftOuter.object(1).endReason() == null
        leftOuter.object(2).lifetime() == LifetimeState.EXPIRED
        leftOuter.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        leftOuter.variables().keySet() == ["function"] as Set

        and:
        outer.object(1).lifetime() == LifetimeState.LIVE
        inner.object(2).lifetime() == LifetimeState.LIVE
        inner.object(3).lifetime() == LifetimeState.LIVE
    }

    def "a scope exit ends only the automatic objects declared in the innermost scope"() {
        when:
        def result = map([
                addrOf("function", AUTOMATIC), addrOf("cache", STATIC), addrOf("ext", UNKNOWN), mal("m"),
                ENTER, addrOf("inner", AUTOMATIC), LEAVE],
                [RUNTIME] * 7)

        then:
        result.objects().keySet() == [1, 2, 3, 4, 5] as Set
        result.object(5).lifetime() == LifetimeState.EXPIRED
        result.object(5).endReason() == LifetimeEndReason.SCOPE_EXIT
        (1..4).every {
            result.object(it).lifetime() == LifetimeState.LIVE && result.object(it).endReason() == null
        }
    }

    def "a static object keeps its lifetime when its block ends"() {
        when:
        def result = map([
                ENTER, addrOf("cache", STATIC), asgn("cache.key", "7"), asgn("saved", "cache"), LEAVE,
                der("saved.key")],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).origin() == STATIC
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
        result.object(1).scalarFields() == [key: 7]
        result.variables() == [saved: AT_1]
    }

    def "a heap object allocated in a block keeps its lifetime when the block ends"() {
        when:
        def result = map([ENTER, mal("m"), LEAVE, der("m.key")], [RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).origin() == MemoryOrigin.HEAP
        result.object(1).allocationFamily() == AllocationFamily.MALLOC
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
        !result.object(1).input()
    }

    def "an input object keeps its lifetime when a block ends"() {
        when:
        def result = map([
                con("p != NULL"), asgn("x", "p.next"), ENTER, asgn("x.key", "1"), LEAVE, der("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2] as Set
        result.objects().values().every {
            it.lifetime() == LifetimeState.LIVE && it.endReason() == null && it.input()
        }
        result.inputStructure().keySet() == [1, 2] as Set
    }

    def "an object of unknown origin keeps its lifetime when a block ends"() {
        when:
        def result = map([ENTER, addrOf("ext", UNKNOWN), asgn("saved", "ext"), LEAVE, der("saved.key")],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).origin() == UNKNOWN
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
    }

    def "an automatic object of the function scope keeps its lifetime when a nested block ends"() {
        when:
        def result = map([addrOf("outer", AUTOMATIC), ENTER, LEAVE, der("outer.key")],
                [RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
    }

    def "the same name in sibling scopes denotes two different objects"() {
        when:
        def result = map([
                ENTER, addrOf("tmp", AUTOMATIC), LEAVE, ENTER, addrOf("tmp", AUTOMATIC), der("tmp.key"), LEAVE],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET, RUNTIME])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2] as Set
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(1) != result.object(2)
        result.variables().isEmpty()
    }

    def "using an object after the end of its scope as #description is a use of an expired object"() {
        when:
        def result = map([ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"), LEAVE] + operations,
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME] + phases)

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        result.terminalOperationIndex() == 4
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.SCOPE_EXIT
        result.object(1).address() == 1

        where:
        description                  | operations              | phases
        "a dereferenced pointer"     | [der("x.key")]          | [TARGET]
        "a store base"               | [asgn("x.key", "5")]    | [RUNTIME]
        "a field-read base"          | [asgn("y", "x.next")]   | [RUNTIME]
        "a numeric constraint base"  | [con("x.key == 5")]     | [RUNTIME]
    }

    def "the diagnostic of a use after the end of a scope names the scope, not a free"() {
        when:
        def result = map([ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"), LEAVE, der("x.key")],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.violationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        result.diagnostic() == "dereference after the scope of the object ended for pointer x"
    }

    def "a use of an object ended by #reason is reported as #kind with the reason kept"() {
        when:
        def error = PathViolationException.useAfterLifetimeEnd("x", reason)

        then:
        error.kind() == kind
        error.lifetimeEndReason() == reason
        error.message == message

        where:
        reason                      | kind                           | message
        LifetimeEndReason.DEALLOCATED | ViolationKind.USE_AFTER_FREE  | "dereference after free of pointer x"
        LifetimeEndReason.SCOPE_EXIT | ViolationKind.USE_AFTER_SCOPE_EXIT | "dereference after the scope of the object ended for pointer x"
        LifetimeEndReason.UNKNOWN   | ViolationKind.DANGLING_POINTER_USE | "dereference after the lifetime of the object ended for an unknown reason for pointer x"
    }

    def "free and scope exit are reported as different violations"() {
        given:
        def freed = map([con("p != NULL"), fre("p"), der("p.key")], [INITIAL, RUNTIME, TARGET])
        def left = map([ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"), LEAVE, der("x.key")],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        expect:
        freed.violationKind() == ViolationKind.USE_AFTER_FREE
        freed.diagnostic() == "dereference after free of pointer p"
        left.violationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        left.violationKind() != freed.violationKind()
    }

    def "free of a live #origin object is rejected and the object keeps its lifetime"() {
        given:
        def mapper = new AddressMapper()

        when:
        mapper.processPath([addrOf("obj", origin)])
        mapper.processPath([fre("obj")])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains(origin.toString())

        when:
        def result = mapper.processPath([der("obj.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null

        where:
        origin << [AUTOMATIC, STATIC]
    }

    def "free of an object of unknown origin is undetermined"() {
        when:
        map([addrOf("ext", UNKNOWN), fre("ext")])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("unknown origin")
    }

    def "free of a pointer to an object whose scope ended is not a double free"() {
        when:
        map([ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"), LEAVE, fre("x")], [RUNTIME] * 5)

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("AUTOMATIC")
    }

    def "a scope exit without a matching entry is rejected"() {
        when:
        map([LEAVE])

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "scope exit without a matching scope entry"
    }

    def "the function scope cannot be left on the path"() {
        given:
        def mapper = new AddressMapper()

        when:
        mapper.processPath([ENTER, LEAVE])
        mapper.processPath([LEAVE])

        then:
        thrown(IllegalArgumentException)
    }

    def "the end of a lifetime is not reversed by later scopes"() {
        when:
        def result = map([ENTER, addrOf("local", AUTOMATIC), LEAVE, ENTER, LEAVE, addrOf("other", AUTOMATIC)],
                [RUNTIME] * 6)

        then:
        result.objects().keySet() == [1, 2] as Set
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.SCOPE_EXIT
        result.object(2).address() == 2
        result.object(2).lifetime() == LifetimeState.LIVE
    }

    def "every reference to an object sees the end of its lifetime and no reference is replaced by NULL"() {
        when:
        def result = map([
                con("p != NULL"), ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"),
                asgn("p.next", "x"), LEAVE, der("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).pointerFields() == [next: AT_2]
        result.variables() == [p: AT_1, x: AT_2]
    }

    def "the input structure is not changed by the end of a lifetime of a local object"() {
        when:
        def result = map([
                con("p != NULL"), ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"),
                asgn("p.next", "x"), LEAVE, der("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.inputStructure().keySet() == [1] as Set
        !result.inputStructure().containsKey(2)
        result.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        result.inputStructure().get(1).origin() == MemoryOrigin.HEAP
        result.inputStructure().get(1).pointerFields().isEmpty()
        result.inputStructure().values().every { it.input() }
        result.object(1).pointerFields() == [next: AT_2]
    }

    def "a dangling value read from an input object is kept and reported when it is used"() {
        given:
        def mapper = new AddressMapper()

        when:
        def result = mapper.processPath([
                con("p != NULL"), ENTER, addrOf("local", AUTOMATIC), asgn("p.next", "local"), LEAVE,
                asgn("y", "p.next")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: AT_1, y: AT_2]
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(1).pointerFields() == [next: AT_2]

        when:
        def use = mapper.processPath([der("y.key")], [TARGET])

        then:
        use.status() == ResultStatus.VIOLATION
        use.violationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        use.diagnostic() == "dereference after the scope of the object ended for pointer y"
        use.terminalOperationIndex() == 0
    }

    def "an object keeps its last field values when its scope ends"() {
        when:
        def result = map([
                ENTER, addrOf("local", AUTOMATIC), asgn("local.next", "NULL"), asgn("local.key", "7"), LEAVE],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.SCOPE_EXIT
        result.object(1).pointerFields() == [next: NULL]
        result.object(1).scalarFields() == [key: 7]
    }

    def "a pointer field of an automatic object is uninitialized until it is defined"() {
        when:
        def result = map([addrOf("local", AUTOMATIC), asgn("local.next", "NULL"), asgn("x", "local.next")],
                [RUNTIME, RUNTIME, RUNTIME])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).pointerFields() == [next: NULL]
        result.variables() == [local: AT_1, x: NULL]
    }

    def "a store into an uninitialized pointer field of an automatic object defines the field in #mode"() {
        when:
        def result = map([addrOf("local", AUTOMATIC), asgn("local.next", "NULL"), asgn("x", "local.next")],
                phases)

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).pointerFields() == [next: NULL]
        result.variables() == [local: AT_1, x: NULL]

        where:
        mode          | phases
        "the static mode"   | null
        "the runtime mode"  | [RUNTIME, RUNTIME, RUNTIME]
    }

    def "reading an uninitialized pointer field of an automatic object by #description is a violation"() {
        when:
        def result = map([con("p != NULL"), addrOf("local", AUTOMATIC)] + operations, [INITIAL, RUNTIME] + phases)

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.UNINITIALIZED_POINTER_USE
        result.terminalOperationIndex() == 2
        result.diagnostic() == "use of uninitialized pointer local.next"
        result.object(2).lifetime() == LifetimeState.LIVE

        where:
        description              | operations                     | phases
        "an assignment"         | [asgn("x", "local.next")]      | [RUNTIME]
        "a field store"         | [asgn("p.next", "local.next")] | [RUNTIME]
        "a NULL equality"       | [con("local.next == NULL")]    | [RUNTIME]
        "a NULL inequality"     | [con("local.next != NULL")]    | [RUNTIME]
        "a pointer equality"    | [con("local.next == p")]       | [RUNTIME]
        "a pointer inequality"  | [con("local.next != p")]       | [RUNTIME]
    }

    def "the fields of a #origin object are not claimed by the mapper"() {
        when:
        def result = map([addrOf("obj", origin), con("obj.key == 5"), con("obj.next == NULL"), der("obj.key")],
                [RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).scalarFields() == [key: 5]
        result.object(1).pointerFields() == [next: NULL]

        where:
        origin << [STATIC, UNKNOWN]
    }

    def "a local object does not enter the input structure through #description"() {
        when:
        map(operations)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "input structure object 1 cannot reference the runtime object 2 in its entry state"

        where:
        description                    | operations
        "a declared link of the input" | [con("p != NULL"), addrOf("local", AUTOMATIC), asgn("p.next", "local")]
        "an equality with the input"   | [con("p != NULL"), addrOf("local", AUTOMATIC), asgn("q", "local"), con("p.next == q")]
    }

    def "a witness object merged into a local object leaves the input structure and ends with it"() {
        when:
        def result = map([
                con("q != NULL"), ENTER, addrOf("local", AUTOMATIC), con("q == local"), LEAVE, der("q.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        result.objects().keySet() == [2] as Set
        result.object(2).origin() == AUTOMATIC
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        result.inputStructure().isEmpty()
        result.variables() == [q: AT_2]
    }

    def "after a scope exit the reachability analysis separates reachable, unreachable and expired objects"() {
        given:
        def result = map([
                con("p != NULL"), asgn("x", "p.next"), mal("m"), ENTER, addrOf("local", AUTOMATIC),
                asgn("p.next", "local"), LEAVE],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME])

        when:
        def snapshot = ReachabilityAnalyzer.analyse(result.structure(), result.objects(), [1])

        then:
        snapshot instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        snapshot.roots() == [1] as Set
        snapshot.reachable() == [1] as Set
        snapshot.unreachable() == [2, 3] as Set
        snapshot.expired() == [4] as Set
        snapshot.referencedExpired() == [4] as Set
        snapshot.undetermined().isEmpty()
    }

    def "an unreachable live object is not expired and an expired object is not unreachable"() {
        given:
        def result = map([mal("m"), ENTER, addrOf("local", AUTOMATIC), LEAVE], [RUNTIME, RUNTIME, RUNTIME, RUNTIME])

        when:
        def snapshot = ReachabilityAnalyzer.analyse(result.structure(), result.objects(), [])

        then:
        snapshot instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        snapshot.unreachable() == [1] as Set
        snapshot.expired() == [2] as Set
        snapshot.reachable().isEmpty()
        snapshot.referencedExpired().isEmpty()
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
    }

    def "the reachability analysis of the input structure does not see local objects"() {
        given:
        def result = map([
                con("p != NULL"), con("x == p.next"), ENTER, addrOf("local", AUTOMATIC),
                asgn("p.next", "local"), LEAVE],
                [INITIAL, INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME])

        when:
        def snapshot = ReachabilityAnalyzer.analyse(result.structure(), result.inputStructure(), [1])

        then:
        result.inputStructure().keySet() == [1, 2] as Set
        result.object(3).lifetime() == LifetimeState.EXPIRED
        snapshot instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        snapshot.reachable() == [1, 2] as Set
        snapshot.unreachable().isEmpty()
        snapshot.expired().isEmpty()
        snapshot.referencedExpired().isEmpty()
    }

    def "an object of unknown origin is classified by its lifetime and reachability, not by an assumed origin"() {
        given:
        def result = map([
                con("p != NULL"), con("x == p.next"), con("x.next == NULL"), addrOf("ext", UNKNOWN),
                ENTER, addrOf("local", AUTOMATIC), LEAVE],
                [INITIAL, INITIAL, INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME])

        when:
        def snapshot = ReachabilityAnalyzer.analyse(result.structure(), result.objects(), [1])

        then:
        result.object(3).origin() == UNKNOWN
        result.object(3).lifetime() == LifetimeState.LIVE
        result.object(4).lifetime() == LifetimeState.EXPIRED
        snapshot instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        snapshot.reachable() == [1, 2] as Set
        snapshot.unreachable() == [3] as Set
        snapshot.expired() == [4] as Set
    }

    def "repeated mapping of one path with scopes gives equal snapshots"() {
        given:
        def operations = [
                con("p != NULL"), ENTER, addrOf("local", AUTOMATIC), asgn("x", "local"),
                asgn("p.next", "x"), LEAVE, ENTER, addrOf("other", AUTOMATIC), der("other.key")]
        def phases = [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET]

        when:
        def first = map(operations, phases)
        def second = map(operations, phases)

        then:
        first.objects() == second.objects()
        first.inputStructure() == second.inputStructure()
        first.variables() == second.variables()
        first.constraints() == second.constraints()
        first.object(2).lifetime() == LifetimeState.EXPIRED
        first.object(3).lifetime() == LifetimeState.LIVE
    }

    def "scope operations combine with declarations, assignments, allocations and frees"() {
        when:
        def result = map([
                con("p != NULL"), ENTER, declare("q"), addrOf("local", AUTOMATIC), asgn("q", "local"),
                mal("m"), asgn("local.next", "m"), asgn("x", "q"), LEAVE, der("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2, 3] as Set
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(2).origin() == AUTOMATIC
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        result.object(2).pointerFields() == [next: AT_3]
        result.object(3).origin() == MemoryOrigin.HEAP
        result.object(3).lifetime() == LifetimeState.LIVE
        result.object(3).endReason() == null
        result.variables() == [p: AT_1, x: AT_2, m: AT_3]
        result.inputStructure().keySet() == [1] as Set
    }

    def "an object declaration is a declaration: #description is rejected"() {
        when:
        map(operations)

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains(message)

        where:
        description                                              | operations                                     | message
        "a second declaration of the same object"                 | [addrOf("local", AUTOMATIC), addrOf("local", AUTOMATIC)] | "object is declared twice: local"
        "a declaration that shadows an object of an outer scope"  | [addrOf("local", AUTOMATIC), ENTER, addrOf("local", AUTOMATIC)] | "shadows a declaration of an outer scope: local"
        "a declaration that shadows a pointer of an outer scope"  | [declare("q"), ENTER, declare("q")]           | "shadows a declaration of an outer scope: q"
    }

    def "two pointers to one local object denote one object and see the same field changes"() {
        when:
        def result = map([
                addrOf("local", AUTOMATIC), asgn("first", "local"), asgn("second", "local"),
                asgn("first.key", "7"), der("second.key")],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1] as Set
        result.variables() == [local: AT_1, first: AT_1, second: AT_1]
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).scalarFields() == [key: 7]
    }

    def "addresses of two different objects are distinct and their fields are independent"() {
        when:
        def result = map([
                addrOf("a", AUTOMATIC), addrOf("b", AUTOMATIC), asgn("first", "a"), asgn("second", "b"),
                asgn("first.key", "1"), der("second.key")],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2] as Set
        result.object(1) != result.object(2)
        result.variables() == [a: AT_1, b: AT_2, first: AT_1, second: AT_2]
        result.object(1).scalarFields() == [key: 1]
        result.object(2).scalarFields().isEmpty()
    }

    def "variables declared in a block are not available after the block"() {
        when:
        def result = map([
                con("p != NULL"), addrOf("local", AUTOMATIC), declare("q"), asgn("copy", "local"),
                ENTER, declareNull("inner"), addrOf("obj", AUTOMATIC), asgn("alias", "obj"), LEAVE,
                der("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: AT_1, local: AT_2, q: UNINITIALIZED, copy: AT_2, alias: AT_3]
        !result.variables().containsKey("inner")
        !result.variables().containsKey("obj")
        result.objects().keySet() == [1, 2, 3] as Set
        result.object(2).lifetime() == LifetimeState.LIVE
        result.object(3).lifetime() == LifetimeState.EXPIRED
        result.inputStructure().keySet() == [1] as Set
    }

    def "a variable of an ended block cannot be #description"() {
        when:
        map([con("p != NULL"), ENTER, addrOf("obj", AUTOMATIC), LEAVE] + operations,
                [INITIAL, RUNTIME, RUNTIME, RUNTIME] + phases)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "variable is used after its scope ended: obj"

        where:
        description                     | operations               | phases
        "dereferenced"                  | [der("obj.key")]         | [TARGET]
        "freed"                         | [fre("obj")]             | [RUNTIME]
        "assigned"                      | [asgn("obj", "NULL")]    | [RUNTIME]
        "compared with NULL"            | [con("obj == NULL")]     | [RUNTIME]
        "compared with another pointer" | [con("obj == p")]        | [RUNTIME]
        "the base of a field constraint" | [con("obj.key == 5")]   | [RUNTIME]
    }

    def "a pointer name can be declared again in a sibling block"() {
        when:
        def result = map([
                ENTER, declareNull("first"), con("first == NULL"), LEAVE,
                ENTER, declare("second"), asgn("second", "p"), der("second.key"), LEAVE],
                [RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET, RUNTIME])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).input()
        result.variables() == [p: AT_1]
    }

    def "outer variables keep their values and alias relations when a block ends"() {
        when:
        def result = map([
                con("p != NULL"), con("r == p"), ENTER, declareNull("t"), asgn("t", "p"), con("t == p"),
                LEAVE, con("r == p"), der("r.key")],
                [INITIAL, INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: AT_1, r: AT_1]
        result.objects().keySet() == [1] as Set
    }

    def "the history of a block stays in the memory after the block ends"() {
        when:
        def result = map([
                con("p != NULL"), ENTER, addrOf("local", AUTOMATIC), asgn("local.key", "7"), LEAVE,
                der("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1, 2] as Set
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        result.object(2).scalarFields() == [key: 7]
        result.variables() == [p: AT_1]
        result.inputStructure().keySet() == [1] as Set
        result.inputStructure().get(1).lifetime() == LifetimeState.LIVE
    }

    def "a variable introduced by a plain assignment stays available after a block ends"() {
        when:
        def result = map([con("p != NULL"), ENTER, asgn("x", "p"), LEAVE, der("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, TARGET])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [p: AT_1, x: AT_1]
    }

    private static heapmapper.model.MappingResult map(List<PathOperation> operations) {
        new AddressMapper().processPath(operations)
    }

    private static heapmapper.model.MappingResult map(
            List<PathOperation> operations, List<OperationPhase> phases) {
        new AddressMapper().processPath(operations, phases)
    }

    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
    private static PathOperation fre(String variable) { new PathOperation.Free(variable) }
    private static PathOperation mal(String variable) { new PathOperation.Malloc(variable) }
    private static PathOperation addrOf(String variable, MemoryOrigin origin) {
        new PathOperation.AddrOf(variable, origin)
    }
    private static PathOperation declare(String variable) {
        new PathOperation.Declare(variable, new PointerValue.UninitializedPtr())
    }
    private static PathOperation declareNull(String variable) {
        new PathOperation.Declare(variable, new PointerValue.NullPtr())
    }
}
