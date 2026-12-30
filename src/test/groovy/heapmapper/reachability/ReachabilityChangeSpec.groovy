package heapmapper.reachability

import heapmapper.mapper.AddressMapper
import heapmapper.model.AllocationFamily
import heapmapper.model.LifetimeState
import heapmapper.model.MappingResult
import heapmapper.model.MemoryObject
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.reachability.ReachabilityChange.Roots.ENTRY_ROOT
import static heapmapper.reachability.ReachabilityChange.Roots.FUNCTION_STATE
import static heapmapper.reachability.ReachabilityChange.Status.CONCLUSIVE
import static heapmapper.reachability.ReachabilityChange.Status.INCONCLUSIVE
import static heapmapper.reachability.ReachabilityChange.Status.UNDETERMINED_ROOTS

class ReachabilityChangeSpec extends Specification {

    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)

    def "an unchanged structure stays reachable: #description"() {
        given:
        def result = map(operations)

        expect:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        caller.status() == CONCLUSIVE
        caller.point() == "TARGET_OPERATION"
        caller.policy() == ENTRY_ROOT
        caller.rootsBefore() == [1] as Set
        caller.rootsAtTarget() == [1] as Set
        caller.addresses(caller.stayedReachable()) == reachable
        caller.addresses(caller.inputObjects()) == reachable
        caller.becameUnreachable().isEmpty()
        caller.becameReachable().isEmpty()
        caller.createdOnPath().isEmpty()
        caller.undetermined().isEmpty()
        caller.objects()*.address() == reachable

        where:
        description               | operations                                                     | reachable
        "one object"              | [con("p != NULL"), der("p.key")]                              | [1]
        "a list of three objects" | [con("p != NULL"), con("x == p.next"), con("y == x.next"), der("y.key")] | [1, 2, 3]
    }

    def "a changed link excludes an object from the part reachable from the entry pointer value"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), con("y == x.next"), asgn("x.next", "NULL"), der("y.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        caller.status() == CONCLUSIVE
        caller.rootsAtTarget() == [1] as Set
        caller.before().reachable() == [1, 2, 3] as Set
        caller.atTarget().reachable() == [1, 2] as Set
        caller.addresses(caller.stayedReachable()) == [1, 2]
        caller.addresses(caller.becameUnreachable()) == [3]
        caller.becameUnreachable()*.input() == [true]
        caller.becameUnreachable()*.lifetime() == [LifetimeState.LIVE]
        caller.endedByDeallocation().isEmpty()
        caller.createdOnPath().isEmpty()

        and:
        def compared = ReachabilityAnalyzer.compare(caller.before(), caller.atTarget())
        compared.becameUnreachable() == [3] as Set
        compared.stayedReachable() == [1, 2] as Set
    }

    def "an excluded element that keeps an additional reference is lost only relative to the entry pointer root"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), con("y == x.next"), asgn("x.next", "NULL"), der("y.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        def state = ReachabilityChangeAnalyzer.analyse(result, FUNCTION_STATE)

        then:
        result.variables() == [p: AT_1, x: AT_2, y: new PointerValue.KnownPtr(3)]
        caller.addresses(caller.becameUnreachable()) == [3]
        state.status() == CONCLUSIVE
        state.rootsBefore() == [1] as Set
        state.rootsAtTarget() == [1, 2, 3] as Set
        state.addresses(state.becameUnreachable()).isEmpty()
        state.addresses(state.stayedReachable()) == [1, 2, 3]
    }

    def "a link that was changed and restored leaves the object reachable at the target point"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), asgn("p.next", "NULL"), asgn("p.next", "x"), der("p.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        expect:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        caller.status() == CONCLUSIVE
        caller.addresses(caller.stayedReachable()) == [1, 2]
        caller.becameUnreachable().isEmpty()
        result.object(1).pointerFields() == [next: AT_2]
    }

    def "several references to one object keep one identity"() {
        given:
        def result = map([con("p != NULL"), con("x == p"), der("p.key")])

        expect:
        result.variables() == [p: AT_1, x: AT_1]
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        caller.objects()*.address() == [1]
        caller.addresses(caller.stayedReachable()) == [1]
        ReachabilityChangeAnalyzer.analyse(result, FUNCTION_STATE).rootsAtTarget() == [1] as Set
    }

    def "a cyclic structure is compared once per object"() {
        given:
        def result = map([con("p != NULL"), con("p.next == p"), der("p.key")])

        expect:
        result.object(1).pointerFields() == [next: AT_1]
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        caller.status() == CONCLUSIVE
        caller.before().reachable() == [1] as Set
        caller.atTarget().reachable() == [1] as Set
        caller.addresses(caller.stayedReachable()) == [1]
        caller.undetermined().isEmpty()
    }

    def "an object reachable through several paths is reported once"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), der("x.key")])

        expect:
        result.object(1).pointerFields() == [next: AT_2]
        result.variables()["x"] == AT_2
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        caller.objects()*.address() == [1, 2]
        caller.addresses(caller.stayedReachable()) == [1, 2]
    }

    def "the entry pointer value is #description"() {
        given:
        def result = map(operations, phases)

        expect:
        result.entryPointer() == entry
        ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT).status() == status

        where:
        description | operations | phases | entry | status
        "known when the first operation shapes it" | [con("p != NULL"), der("p.key")] | null | AT_1 | CONCLUSIVE
        "NULL when the entry pointer is NULL" | [con("p == NULL")] | null | new PointerValue.NullPtr() | CONCLUSIVE
        "copied through another variable before any constraint" | [asgn("q", "p"), der("q.key")] | null | AT_1 | CONCLUSIVE
        "kept when the copy in another variable survives a reassignment" | [con("p != NULL"), asgn("q", "p"), asgn("p", "NULL"), der("q.key")] | null | AT_1 | CONCLUSIVE
        "unknown when the path never observes the entry pointer" | [con("q != NULL"), der("q.key")] | null | null | UNDETERMINED_ROOTS
        "unknown when an assignment precedes the first observation" | [con("q != NULL"), asgn("p", "q"), der("p.key")] | null | null | UNDETERMINED_ROOTS
        "unknown when a declaration precedes the first observation" | [new PathOperation.Declare("p", new PointerValue.NullPtr()), der("p.key")] | null | null | UNDETERMINED_ROOTS
        "unknown when an allocation of the root variable precedes the first observation" | [mal("p"), der("p.key")] | null | null | UNDETERMINED_ROOTS
    }

    def "a later constraint does not restore the entry pointer value after it was obscured"() {
        given:
        def result = map([con("q != NULL"), asgn("p", "q"), con("p != NULL"), der("p.key")])

        expect:
        result.variables() == [p: AT_1, q: AT_1]
        result.entryPointer() == null
        ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT).status() == UNDETERMINED_ROOTS
    }

    def "a reassignment of the root variable does not lose the object that the entry pointer named at the call"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), con("x.next == NULL"), asgn("p", "x"), der("p.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        def state = ReachabilityChangeAnalyzer.analyse(result, FUNCTION_STATE)

        then:
        result.entryPointer() == AT_1
        result.variables() == [p: AT_2, x: AT_2]
        caller.rootsAtTarget() == [1] as Set
        caller.addresses(caller.stayedReachable()) == [1, 2]
        caller.becameUnreachable().isEmpty()

        and:
        state.status() == CONCLUSIVE
        state.rootsAtTarget() == [2] as Set
        state.addresses(state.becameUnreachable()) == [1]
        state.addresses(state.stayedReachable()) == [2]
    }

    def "with an unknown field of the reachable part the function-state view stays open"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), asgn("p", "x"), der("p.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        when:
        def state = ReachabilityChangeAnalyzer.analyse(result, FUNCTION_STATE)

        then:
        state.status() == INCONCLUSIVE
        state.rootsAtTarget() == [2] as Set
        state.addresses(state.stayedReachable()) == [2]
        state.addresses(state.undetermined()) == [1]
        state.becameUnreachable().isEmpty()
    }

    def "the entry pointer keeps its first value through #description"() {
        given:
        def result = map(operations)

        expect:
        result.entryPointer() == AT_1
        result.variables()[variable] == AT_1
        result.object(1).input()
        ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT).rootsAtTarget() == [1] as Set

        where:
        description                | variable | operations
        "an alias constraint"      | "p"      | [con("q != NULL"), con("p == q")]
        "a merge of two witnesses" | "p"      | [con("x != NULL"), con("x.key == 5"), con("p != NULL"), con("p == x"), der("p.key")]
    }

    def "the end of the lifetime of an input object by deallocation is not a loss of reachability"() {
        given:
        def result = map([con("p != NULL"), fre("p")], [INITIAL_STATE_CONSTRAINT, TARGET_OPERATION])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        caller.status() == CONCLUSIVE
        caller.addresses(caller.endedByDeallocation()) == [1]
        caller.addresses(caller.endedByScopeExit()).isEmpty()
        caller.becameUnreachable().isEmpty()
        caller.stayedReachable().isEmpty()
        def ended = caller.objects()[0]
        ended.reachableBefore() == Optional.of(true)
        ended.reachableAtTarget() == Optional.of(false)
        ended.input()
        !ended.createdOnPath()
        ended.origin() == MemoryOrigin.HEAP
        ended.allocationFamily() == AllocationFamily.MALLOC
        !ended.undetermined()
    }

    def "an automatic object that ends by scope exit is reported separately from heap objects"() {
        given:
        def result = map([con("p != NULL"), enter(), addrOf("local"), asgn("local.next", "p"), leave(), der("p.key")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        caller.status() == CONCLUSIVE
        caller.addresses(caller.createdOnPath()) == [2]
        caller.addresses(caller.endedByScopeExit()) == [2]
        caller.addresses(caller.endedByDeallocation()).isEmpty()
        caller.heapObjectsOutsideRoots().isEmpty()
        caller.nonHeapObjectsOutsideRoots().isEmpty()
        caller.addresses(caller.stayedReachable()) == [1]
        caller.stayedReachable()*.input() == [true]
        def local = caller.objects()[1]
        !local.input()
        local.createdOnPath()
        local.stayedReachable() == false
        local.becameReachable() == false
        local.origin() == MemoryOrigin.AUTOMATIC
        local.reachableBefore().isEmpty()
        local.reachableAtTarget() == Optional.of(false)
        !local.undetermined()
    }

    def "a live #origin object created on the path is not a lost heap object"() {
        given:
        def result = map([con("p != NULL"), con("p.next == NULL"), creation, der("p.key")])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        def state = ReachabilityChangeAnalyzer.analyse(result, FUNCTION_STATE)

        then:
        caller.status() == CONCLUSIVE
        caller.addresses(caller.createdOnPath()) == [2]
        caller.addresses(caller.nonHeapObjectsOutsideRoots()) == [2]
        caller.heapObjectsOutsideRoots().isEmpty()
        caller.becameUnreachable().isEmpty()
        caller.objects()[1].origin() == origin
        caller.objects()[1].reachableBefore().isEmpty()
        state.status() == CONCLUSIVE
        state.rootsAtTarget() == [1, 2] as Set
        state.atTarget().reachable() == [1, 2] as Set
        state.objects()[1].reachableAtTarget() == Optional.of(true)
        state.objects()[1].becameReachable() == false
        state.nonHeapObjectsOutsideRoots().isEmpty()

        where:
        origin                 | creation
        MemoryOrigin.AUTOMATIC | new PathOperation.AddrOf("local", MemoryOrigin.AUTOMATIC)
        MemoryOrigin.STATIC    | new PathOperation.AddrOf("cache", MemoryOrigin.STATIC)
    }

    def "an unknown field of a reachable object leaves the reachability of other objects undetermined"() {
        given:
        def result = map([con("p != NULL"), addrOf("local"), der("p.key")])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        caller.status() == INCONCLUSIVE
        caller.atTarget() instanceof ReachabilityAnalyzer.Snapshot.Inconclusive
        caller.addresses(caller.undetermined()) == [2]
        caller.addresses(caller.stayedReachable()) == [1]
        caller.becameUnreachable().isEmpty()
        caller.nonHeapObjectsOutsideRoots().isEmpty()
        caller.objects()[1].reachableAtTarget().isEmpty()
    }

    def "an uninitialized pointer field is not read as NULL"() {
        given:
        def result = map([con("p != NULL"), addrOf("local"), asgn("p.next", "local"), addrOf("other"), der("p.key")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        result.object(2).pointerFields() == [next: new PointerValue.UninitializedPtr()]
        result.object(1).pointerFields() == [next: AT_2]
        result.inputStructure().get(1).pointerFields().isEmpty()
        caller.status() == INCONCLUSIVE
        caller.addresses(caller.stayedReachable()) == [1]
        caller.addresses(caller.undetermined()) == [3]
        caller.becameUnreachable().isEmpty()
        ((ReachabilityAnalyzer.Snapshot.Inconclusive) caller.atTarget()).undetermined()*.reason() ==
                [ReachabilityAnalyzer.UndeterminedReason.UNINITIALIZED]
    }

    def "an unknown value of a variable in scope leaves the function-state view open but not the entry-root view"() {
        given:
        def result = map([con("p != NULL"), new PathOperation.Declare("q", new PointerValue.UnknownPtr()), der("p.key")])

        when:
        def caller = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        def state = ReachabilityChangeAnalyzer.analyse(result, FUNCTION_STATE)

        then:
        caller.status() == CONCLUSIVE
        caller.addresses(caller.stayedReachable()) == [1]
        state.status() == INCONCLUSIVE
        state.rootsAtTarget() == [1] as Set
        state.addresses(state.stayedReachable()) == [1]
        state.addresses(state.undetermined()).isEmpty()
    }

    def "without a recorded entry pointer the roots are undetermined"() {
        given:
        def legacy = new MappingResult([1: MemoryObject.heap(1, AllocationFamily.MALLOC, true)], [p: AT_1], [],
                "target_function", "p", StructureModel.defaultNode(), ResultStatus.SAFE, null, "", null)

        when:
        def change = ReachabilityChangeAnalyzer.analyse(legacy, ENTRY_ROOT)

        then:
        legacy.entryPointer() == null
        change.status() == UNDETERMINED_ROOTS
        change.before() == null
        change.atTarget() == null
        change.rootsAtTarget().isEmpty()
        change.objects()*.address() == [1]
        change.objects()[0].reachableBefore().isEmpty()
        change.addresses(change.undetermined()) == [1]
    }

    def "an empty input structure gives an empty conclusive comparison"() {
        given:
        def result = map([con("p == NULL")])

        when:
        def change = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        result.entryPointer() == new PointerValue.NullPtr()
        change.status() == CONCLUSIVE
        change.rootsBefore().isEmpty()
        change.rootsAtTarget().isEmpty()
        change.before().reachable().isEmpty()
        change.atTarget().reachable().isEmpty()
        change.objects().isEmpty()
    }

    def "the analysis changes neither snapshot and returns unmodifiable collections"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), asgn("x.next", "NULL"), der("x.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])
        def objectsBefore = new LinkedHashMap<>(result.objects())
        def inputBefore = new LinkedHashMap<>(result.inputStructure())
        def variablesBefore = new LinkedHashMap<>(result.variables())

        when:
        def change = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        result.objects() == objectsBefore
        result.inputStructure() == inputBefore
        result.variables() == variablesBefore
        result.object(2).pointerFields() == [next: new PointerValue.NullPtr()]
        result.inputStructure().get(2).pointerFields().isEmpty()

        when:
        change.objects().clear()

        then:
        thrown(UnsupportedOperationException)

        when:
        change.rootsAtTarget().add(9)

        then:
        thrown(UnsupportedOperationException)
    }

    def "the classification does not depend on the order of the maps"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), addrOf("local"), asgn("x.next", "NULL"), der("x.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION])
        def objects = new LinkedHashMap<Integer, MemoryObject>()
        result.objects().keySet().toList().reverse().each { objects.put(it, result.object(it)) }
        def input = new LinkedHashMap<Integer, MemoryObject>()
        result.inputStructure().keySet().toList().reverse().each { input.put(it, result.inputStructure().get(it)) }
        def variables = new LinkedHashMap<String, PointerValue>()
        result.variables().keySet().toList().reverse().each { variables.put(it, result.variables()[it]) }
        def reordered = new MappingResult(objects, input, variables, result.constraints(), result.targetFunction(),
                result.rootVariable(), result.structure(), result.status(), result.violationKind(),
                result.diagnostic(), result.terminalOperationIndex(), result.entryPointer())

        expect:
        reordered.objects().keySet().toList() == [3, 2, 1]
        [ENTRY_ROOT, FUNCTION_STATE].every { policy ->
            ReachabilityChangeAnalyzer.analyse(reordered, policy) == ReachabilityChangeAnalyzer.analyse(result, policy)
        }
    }

    def "the comparison is repeatable"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), fre("x"), der("p.key")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        expect:
        def first = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        def second = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        first == second
        first.objects() == second.objects()
        first.addresses(first.endedByDeallocation()) == [2]
        first.addresses(first.stayedReachable()) == [1]
        first.atTarget().referencedExpired() == [2] as Set
    }

    def "every result names the target point, the moment and the partially defined mapper basis"() {
        given:
        def result = map([con("p != NULL"), con("x == p.next"), der("x.key")])

        expect:
        [ENTRY_ROOT, FUNCTION_STATE].every { policy ->
            def change = ReachabilityChangeAnalyzer.analyse(result, policy)
            change.point() == ReachabilityChange.TARGET_POINT
            change.basis() == ReachabilityChange.MAPPER_STATE
            change.basis().startsWith("MAPPER_STATE_PARTIALLY_DEFINED")
        }
        ReachabilityChange.TARGET_MOMENT.startsWith("state after the target operation")
    }

    def "the state at the target point is #moment"() {
        given:
        def result = map(operations, phases)
        def before = map(operations.take(operations.size() - 1), phases == null ? null : phases.take(phases.size() - 1))

        expect:
        def change = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)
        change.point() == ReachabilityChange.TARGET_POINT
        check(change, result, before)

        where:
        moment << [
                "after a read target, identical to the state before it",
                "after a deallocation target, the lifetime already ended",
                "at a violated target, the violated operation has no effect"]
        operations << [
                [con("p != NULL"), con("x == p.next"), der("x.key")],
                [con("p != NULL"), fre("p")],
                [con("p != NULL"), con("x == p.next"), fre("x"), der("x.key")]]
        phases << [null, [INITIAL_STATE_CONSTRAINT, TARGET_OPERATION],
                   [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION]]
        check << [
                { c, r, b -> r.objects() == b.objects() && c.addresses(c.stayedReachable()) == [1, 2] },
                { c, r, b -> b.object(1).lifetime() == LifetimeState.LIVE && c.addresses(c.endedByDeallocation()) == [1] },
                { c, r, b -> r.status() == ResultStatus.VIOLATION && b.objects() == r.objects() && c.addresses(c.endedByDeallocation()) == [2] && c.atTarget().referencedExpired() == [2] as Set }]
    }

    def "a #description link is treated as #treatment in the mapper basis"() {
        when:
        def change = ReachabilityChangeAnalyzer.analyse(result, ENTRY_ROOT)

        then:
        change.basis().startsWith("MAPPER_STATE_PARTIALLY_DEFINED")
        change.status() == status
        change.atTarget().undetermined()*.reason() == reasons

        where:
        description | treatment | result | status | reasons
        "NULL written by the path" | "no link" | mapped([con("p != NULL"), addrOf("other"), asgn("p.next", "NULL"), der("p.key")], [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION]) | CONCLUSIVE | []
        "absent in the mapper although the generator would default it to NULL" | "an undetermined link" | mapped([con("p != NULL"), addrOf("other"), der("p.key")], null) | INCONCLUSIVE | [ReachabilityAnalyzer.UndeterminedReason.ABSENT]
        "holding an unknown value" | "an undetermined link" | handBuilt(new PointerValue.UnknownPtr()) | INCONCLUSIVE | [ReachabilityAnalyzer.UndeterminedReason.UNKNOWN]
        "uninitialized in an automatic object" | "an undetermined link" | mapped([con("p != NULL"), addrOf("local"), asgn("p.next", "local"), addrOf("other"), der("p.key")], [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION]) | INCONCLUSIVE | [ReachabilityAnalyzer.UndeterminedReason.UNINITIALIZED]
        "fully described structure" | "no undetermined link" | mapped([con("p != NULL"), con("p.next == NULL"), der("p.key")], null) | CONCLUSIVE | []
    }

    private static MappingResult handBuilt(PointerValue link) {
        def entry = MemoryObject.heap(1, AllocationFamily.MALLOC, true).withPointerField("next", link)
        new MappingResult([1: entry, 2: MemoryObject.automatic(2)], [1: entry], [p: AT_1], [],
                "target_function", "p", StructureModel.defaultNode(), ResultStatus.SAFE, null, "", null, AT_1)
    }

    private static MappingResult mapped(List<PathOperation> operations, List phases) {
        new AddressMapper().processPath(operations, phases)
    }

    private static MappingResult map(List<PathOperation> operations, List phases = null) {
        new AddressMapper().processPath(operations, phases)
    }

    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
    private static PathOperation mal(String variable) { new PathOperation.Malloc(variable) }
    private static PathOperation fre(String variable) { new PathOperation.Free(variable) }
    private static PathOperation enter() { new PathOperation.EnterScope() }
    private static PathOperation leave() { new PathOperation.LeaveScope() }
    private static PathOperation addrOf(String variable) {
        new PathOperation.AddrOf(variable, MemoryOrigin.AUTOMATIC)
    }
}
