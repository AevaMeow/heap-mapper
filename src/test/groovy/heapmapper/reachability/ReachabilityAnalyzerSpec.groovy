package heapmapper.reachability

import heapmapper.extractor.OperationPhase
import heapmapper.mapper.AddressMapper
import heapmapper.model.AllocationFamily
import heapmapper.model.FieldModel
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MappingResult
import heapmapper.model.MemoryObject
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.StructureModel
import spock.lang.Specification
import spock.lang.Timeout

import java.util.concurrent.TimeUnit

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.reachability.ReachabilityAnalyzer.UndeterminedReason.ABSENT
import static heapmapper.reachability.ReachabilityAnalyzer.UndeterminedReason.UNKNOWN
import static heapmapper.reachability.ReachabilityAnalyzer.UndeterminedReason.UNINITIALIZED

class ReachabilityAnalyzerSpec extends Specification {

    private static final def NULL = new PointerValue.NullPtr()
    private static final def UNKNOWN_VALUE = new PointerValue.UnknownPtr()
    private static final def UNINITIALIZED_VALUE = new PointerValue.UninitializedPtr()

    private static final StructureModel LIST = new StructureModel("Cell", [
        FieldModel.intField("value"),
        FieldModel.pointerField("next", "Cell")
    ])
    private static final StructureModel PAIR = new StructureModel("Pair", [
        FieldModel.intField("value"),
        FieldModel.pointerField("next", "Pair"),
        FieldModel.pointerField("prev", "Pair")
    ])
    private static final StructureModel TREE = new StructureModel("Tree", [
        FieldModel.intField("value"),
        FieldModel.pointerField("left", "Tree"),
        FieldModel.pointerField("right", "Tree")
    ])

    private static final Map<Integer, MemoryObject> TREE_OBJECTS = [
        1: live(1, [left: at(2), right: at(3)]),
        2: live(2, [left: at(4), right: at(5)]),
        3: live(3, [left: at(6), right: NULL]),
        4: leaf(4),
        5: leaf(5),
        6: leaf(6)
    ]

    def "an empty structure has nothing to reach"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [:], [])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        result.roots() == [] as Set
        result.reachable() == [] as Set
        result.unreachable() == [] as Set
        result.expired() == [] as Set
        result.undetermined() == [] as Set
    }

    def "a single object is reachable only when it is a root or is referenced"() {
        expect:
        conclusive(LIST, [1: live(1)], [1]).reachable() == [1] as Set
        conclusive(LIST, [1: live(1)], [1]).unreachable() == [] as Set
        conclusive(LIST, [1: live(1)], []).reachable() == [] as Set
        conclusive(LIST, [1: live(1)], []).unreachable() == [1] as Set
    }

    def "a singly linked list is reachable from its head"() {
        given:
        def list = [
            1: live(1, [next: at(2)]),
            2: live(2, [next: at(3)]),
            3: live(3, [next: NULL])
        ]

        expect:
        conclusive(LIST, list, [1]).reachable() == [1, 2, 3] as Set
        conclusive(LIST, list, [1]).unreachable() == [] as Set
        conclusive(LIST, list, [2]).reachable() == [2, 3] as Set
        conclusive(LIST, list, [2]).unreachable() == [1] as Set
    }

    def "back links of a doubly linked list do not count an object twice"() {
        given:
        def list = [
            1: live(1, [next: at(2), prev: NULL]),
            2: live(2, [next: at(3), prev: at(1)]),
            3: live(3, [next: NULL, prev: at(2)])
        ]

        expect:
        conclusive(PAIR, list, [1]).reachable() == [1, 2, 3] as Set
        conclusive(PAIR, list, [1]).reachable().size() == 3
        conclusive(PAIR, list, [3]).reachable() == [1, 2, 3] as Set
    }

    def "a binary tree is reachable from the root or from a subtree"() {
        expect:
        conclusive(TREE, TREE_OBJECTS, [1]).reachable() == [1, 2, 3, 4, 5, 6] as Set
        conclusive(TREE, TREE_OBJECTS, [3]).reachable() == [3, 6] as Set
        conclusive(TREE, TREE_OBJECTS, [3]).unreachable() == [1, 2, 4, 5] as Set
    }

    def "several roots cover the union of their reachable parts"() {
        expect:
        conclusive(TREE, TREE_OBJECTS, [2, 3]).reachable() == [2, 3, 4, 5, 6] as Set
        conclusive(TREE, TREE_OBJECTS, [2, 3]).unreachable() == [1] as Set
        conclusive(TREE, TREE_OBJECTS, [3, 2]).roots() == [2, 3] as Set
        conclusive(TREE, TREE_OBJECTS, [3, 2]) == conclusive(TREE, TREE_OBJECTS, [2, 3])
    }

    def "an object with several incoming references is reachable once"() {
        given:
        def dag = [
            1: live(1, [left: at(2), right: at(3)]),
            2: live(2, [left: at(4), right: NULL]),
            3: live(3, [left: at(4), right: NULL]),
            4: leaf(4)
        ]

        expect:
        conclusive(TREE, dag, [1]).reachable() == [1, 2, 3, 4] as Set
        conclusive(TREE, dag, [1]).reachable().size() == 4
    }

    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    def "a cyclic structure is traversed once and the analysis terminates"() {
        given:
        def cycle = [
            1: live(1, [next: at(2)]),
            2: live(2, [next: at(3)]),
            3: live(3, [next: at(1)])
        ]

        expect:
        conclusive(LIST, cycle, [1]).reachable() == [1, 2, 3] as Set
        conclusive(LIST, cycle, [2]).reachable() == [1, 2, 3] as Set
    }

    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    def "a reference of an object to itself is followed once"() {
        expect:
        conclusive(LIST, [1: live(1, [next: at(1)])], [1]).reachable() == [1] as Set
    }

    def "independent components are separated by the chosen root"() {
        given:
        def forest = [
            1: live(1, [next: at(2)]),
            2: live(2, [next: NULL]),
            3: live(3, [next: at(4)]),
            4: live(4, [next: NULL])
        ]

        expect:
        conclusive(LIST, forest, [3]).reachable() == [3, 4] as Set
        conclusive(LIST, forest, [3]).unreachable() == [1, 2] as Set
        conclusive(LIST, forest, [1, 3]).unreachable() == [] as Set
    }

    def "a link change between existing objects moves one object out of the reachable part"() {
        given:
        def before = conclusive(LIST, [
            1: live(1, [next: at(2)]),
            2: live(2, [next: at(3)]),
            3: live(3, [next: NULL])], [1])
        def after = conclusive(LIST, [
            1: live(1, [next: at(3)]),
            2: live(2, [next: NULL]),
            3: live(3, [next: NULL])], [1])

        when:
        def change = ReachabilityAnalyzer.compare(before, after)

        then:
        change.stayedReachable() == [1, 3] as Set
        change.becameUnreachable() == [2] as Set
        change.becameReachable() == [] as Set
        change.lifetimeEnded() == [] as Set
        change.appeared() == [] as Set
        change.disappeared() == [] as Set
        !change.unchanged()
    }

    def "an alternative link keeps an object reachable"() {
        given:
        def before = conclusive(TREE, [
            1: live(1, [left: at(2), right: at(3)]),
            2: live(2, [left: at(4), right: NULL]),
            3: live(3, [left: NULL, right: NULL]),
            4: leaf(4)], [1])
        def after = conclusive(TREE, [
            1: live(1, [left: NULL, right: at(3)]),
            2: leaf(2),
            3: live(3, [left: at(4), right: NULL]),
            4: leaf(4)], [1])

        when:
        def change = ReachabilityAnalyzer.compare(before, after)

        then:
        before.reachable() == [1, 2, 3, 4] as Set
        after.reachable() == [1, 3, 4] as Set
        after.unreachable() == [2] as Set
        change.stayedReachable() == [1, 3, 4] as Set
        change.becameUnreachable() == [2] as Set
        change.becameReachable() == [] as Set
    }

    def "an unknown pointer value in the reachable part leaves objects outside unclassified"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [1: live(1, [next: UNKNOWN_VALUE]), 2: live(2)], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Inconclusive
        result.reachable() == [1] as Set
        result.undetermined() == [new ReachabilityAnalyzer.UndeterminedLink(1, "next", UNKNOWN)] as Set
        !result.respondsTo("unreachable")
    }

    def "an unknown pointer value does not matter when no live object is outside"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [1: live(1, [next: UNKNOWN_VALUE])], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        result.reachable() == [1] as Set
        result.unreachable() == [] as Set
        result.undetermined() == [new ReachabilityAnalyzer.UndeterminedLink(1, "next", UNKNOWN)] as Set
    }

    def "an unknown pointer value outside the reachable part is not reported"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [1: live(1, [next: NULL]), 2: live(2, [next: UNKNOWN_VALUE])], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        result.unreachable() == [2] as Set
        result.undetermined() == [] as Set
    }

    def "an uninitialized pointer field is reported with its own reason"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [1: live(1, [next: UNINITIALIZED_VALUE]), 2: live(2)], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Inconclusive
        result.undetermined() == [new ReachabilityAnalyzer.UndeterminedLink(1, "next", UNINITIALIZED)] as Set
    }

    def "a declared pointer field without an entry is an unknown value, not a NULL link"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [1: live(1), 2: live(2)], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Inconclusive
        result.reachable() == [1] as Set
        result.undetermined() == [new ReachabilityAnalyzer.UndeterminedLink(1, "next", ABSENT)] as Set
        !result.respondsTo("unreachable")

        when:
        def complete = ReachabilityAnalyzer.analyse(LIST, [1: live(1), 2: live(2)], [1, 2])

        then:
        complete instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        complete.reachable() == [1, 2] as Set
        complete.unreachable() == [] as Set
        complete.undetermined() == [
            new ReachabilityAnalyzer.UndeterminedLink(1, "next", ABSENT),
            new ReachabilityAnalyzer.UndeterminedLink(2, "next", ABSENT)] as Set
    }

    def "an explicitly stored NULL link is distinguished from an absent entry"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [1: live(1, [next: NULL]), 2: live(2, [next: NULL])], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        result.unreachable() == [2] as Set
        result.undetermined() == [] as Set
    }

    def "links of an object with ended lifetime are history and are not followed"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [
            1: live(1, [next: at(2)]),
            2: freed(2, [next: at(3)]),
            3: live(3, [next: NULL])], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        result.reachable() == [1] as Set
        result.unreachable() == [3] as Set
        result.expired() == [2] as Set
        result.referencedExpired() == [2] as Set
        result.undetermined() == [] as Set
    }

    def "an expired object outside the reachable part is only reported as expired"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [
            1: live(1, [next: NULL]),
            2: freed(2, [next: UNKNOWN_VALUE])], [1])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        result.reachable() == [1] as Set
        result.unreachable() == [] as Set
        result.expired() == [2] as Set
        result.referencedExpired() == [] as Set
        result.undetermined() == [] as Set
    }

    def "an expired root is reported as referenced and stops the traversal"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [
            1: live(1, [next: NULL]),
            2: freed(2, [next: at(1)])], [2])

        then:
        result instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        result.reachable() == [] as Set
        result.unreachable() == [1] as Set
        result.expired() == [2] as Set
        result.referencedExpired() == [2] as Set
    }

    def "reachable, unreachable and expired objects partition a conclusive snapshot"() {
        when:
        def result = ReachabilityAnalyzer.analyse(LIST, [
            1: live(1, [next: at(2)]),
            2: freed(2),
            3: live(3, [next: NULL]),
            4: freed(4, [next: NULL])], [1])

        then:
        result.reachable() == [1] as Set
        result.unreachable() == [3] as Set
        result.expired() == [2, 4] as Set
        result.referencedExpired() == [2] as Set
        result.reachable() + result.unreachable() + result.expired() == [1, 2, 3, 4] as Set
    }

    def "a reference to an object absent from the snapshot leaves the result open"() {
        when:
        def dangling = ReachabilityAnalyzer.analyse(LIST, [1: live(1, [next: at(9)])], [1])
        def absentRoot = ReachabilityAnalyzer.analyse(LIST, [1: live(1, [next: NULL])], [1, 5])

        then:
        dangling instanceof ReachabilityAnalyzer.Snapshot.Inconclusive
        dangling.missing() == [9] as Set
        dangling.reachable() == [1] as Set
        absentRoot instanceof ReachabilityAnalyzer.Snapshot.Inconclusive
        absentRoot.missing() == [5] as Set
        absentRoot.roots() == [1, 5] as Set
    }

    def "snapshots of the entry and the current structure are analysed independently"() {
        given:
        def mapping = relinkedTail()
        def head = mapping.env()["head"]

        when:
        def entry = ReachabilityAnalyzer.analyse(mapping.structure(), mapping.inputStructure(), [head])
        def current = ReachabilityAnalyzer.analyse(mapping.structure(), mapping.objects(), [head])
        def change = ReachabilityAnalyzer.compare(entry, current)

        then:
        entry instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        current instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        mapping.inputStructure().keySet() == [1, 2] as Set
        mapping.objects().keySet() == [1, 2] as Set
        entry.reachable() == [1, 2] as Set
        entry.unreachable() == [] as Set
        current.reachable() == [1] as Set
        current.unreachable() == [2] as Set
        change.becameUnreachable() == [2] as Set

        and: "the entry structure keeps the link that the runtime store removed"
        mapping.inputStructure()[1].pointerFields() == [next: at(2)]
        mapping.object(1).pointerFields() == [next: NULL]
        mapping.object(2).pointerFields() == [:]

        and: "analysing the current state again does not change the entry result"
        ReachabilityAnalyzer.analyse(mapping.structure(), mapping.inputStructure(), [head]) == entry
    }

    def "demonstration: a relinked list moves its tail out of the head's reachable part"() {
        given:
        def mapping = relinkedTail()
        def head = mapping.env()["head"]
        def node = mapping.env()["node"]

        when:
        def entry = ReachabilityAnalyzer.analyse(mapping.structure(), mapping.inputStructure(), [head])
        def currentFromHead = ReachabilityAnalyzer.analyse(mapping.structure(), mapping.objects(), [head])
        def entryFromBoth = ReachabilityAnalyzer.analyse(mapping.structure(), mapping.inputStructure(), [head, node])
        def currentFromBoth = ReachabilityAnalyzer.analyse(mapping.structure(), mapping.objects(), [head, node])

        then:
        entry.roots() == [1] as Set
        entry.reachable() == [1, 2] as Set
        currentFromHead.reachable() == [1] as Set
        currentFromHead.unreachable() == [2] as Set
        currentFromHead.undetermined() == [] as Set
        ReachabilityAnalyzer.compare(entry, currentFromHead).becameUnreachable() == [2] as Set

        and: "the tail stays reachable when the variable that keeps it is a root"
        currentFromBoth.roots() == [1, 2] as Set
        currentFromBoth.reachable() == [1, 2] as Set
        currentFromBoth.unreachable() == [] as Set
        ReachabilityAnalyzer.compare(entryFromBoth, currentFromBoth).unchanged()
    }

    def "repeated analysis of equal snapshots gives equal results whatever the map order"() {
        given:
        def objects = new LinkedHashMap<Integer, MemoryObject>()
        objects.put(3, live(3, [next: at(1)]))
        objects.put(1, live(1, [next: at(2)]))
        objects.put(2, live(2, [next: NULL]))
        def reversed = new LinkedHashMap<Integer, MemoryObject>()
        [2, 1, 3].each { reversed.put(it, objects[it]) }
        def hashed = new HashMap<Integer, MemoryObject>(objects)
        def copy = new LinkedHashMap<Integer, MemoryObject>(objects)

        when:
        def first = ReachabilityAnalyzer.analyse(LIST, objects, [3])
        def second = ReachabilityAnalyzer.analyse(LIST, objects, [3])

        then:
        first == second
        first == ReachabilityAnalyzer.analyse(LIST, reversed, [3])
        first == ReachabilityAnalyzer.analyse(LIST, hashed, [3])
        objects == copy
    }

    def "returned collections reject modification"() {
        given:
        def result = conclusive(TREE, TREE_OBJECTS, [1])

        when:
        result.reachable().add(7)

        then:
        thrown(UnsupportedOperationException)

        when:
        result.undetermined().add(new ReachabilityAnalyzer.UndeterminedLink(1, "left", UNKNOWN))

        then:
        thrown(UnsupportedOperationException)

        when:
        ReachabilityAnalyzer.compare(result, result).stayedReachable().add(7)

        then:
        thrown(UnsupportedOperationException)
    }

    def "snapshots analysed from different roots are not compared"() {
        given:
        def before = conclusive(TREE, TREE_OBJECTS, [1])
        def after = conclusive(TREE, TREE_OBJECTS, [2])

        when:
        ReachabilityAnalyzer.compare(before, after)

        then:
        thrown(IllegalArgumentException)
    }

    def "an object stored under another address is rejected"() {
        when:
        ReachabilityAnalyzer.analyse(LIST, [1: live(2)], [1])

        then:
        thrown(IllegalArgumentException)
    }

    def "identifiers of objects stay the same between two snapshots"() {
        given:
        def before = conclusive(LIST, [1: live(1, [next: at(2)]), 2: live(2, [next: NULL])], [1])
        def after = conclusive(LIST, [1: live(1, [next: NULL]), 2: live(2, [next: at(1)])], [1])

        when:
        def change = ReachabilityAnalyzer.compare(before, after)

        then:
        before.reachable()*.intValue() == [1, 2]
        after.reachable()*.intValue() == [1]
        change.appeared() == [] as Set
        change.disappeared() == [] as Set
        change.becameUnreachable() == [2] as Set
    }

    def "a comparison reports objects that appeared and objects that disappeared"() {
        given:
        def before = conclusive(LIST, [1: live(1, [next: at(2)]), 2: live(2, [next: NULL])], [1])

        when:
        def grown = ReachabilityAnalyzer.compare(before, conclusive(LIST, [
            1: live(1, [next: at(2)]),
            2: live(2, [next: at(3)]),
            3: live(3, [next: NULL])], [1]))
        def shrunk = ReachabilityAnalyzer.compare(before, conclusive(LIST, [
            1: live(1, [next: NULL])], [1]))

        then:
        grown.appeared() == [3] as Set
        grown.disappeared() == [] as Set
        grown.becameReachable() == [] as Set
        grown.stayedReachable() == [1, 2] as Set
        shrunk.appeared() == [] as Set
        shrunk.disappeared() == [2] as Set
        shrunk.becameUnreachable() == [] as Set
        shrunk.stayedReachable() == [1] as Set
    }

    def "a comparison separates a lost link from an ended lifetime"() {
        given:
        def before = conclusive(LIST, [1: live(1, [next: at(2)]), 2: live(2, [next: NULL])], [1])

        when:
        def released = ReachabilityAnalyzer.compare(before, conclusive(LIST, [
            1: live(1, [next: at(2)]), 2: freed(2, [next: NULL])], [1]))
        def detached = ReachabilityAnalyzer.compare(before, conclusive(LIST, [
            1: live(1, [next: NULL]), 2: live(2, [next: NULL])], [1]))
        def releasedAndDetached = ReachabilityAnalyzer.compare(before, conclusive(LIST, [
            1: live(1, [next: NULL]), 2: freed(2, [next: NULL])], [1]))

        then:
        released.becameUnreachable() == [] as Set
        released.lifetimeEnded() == [2] as Set
        released.stayedReachable() == [1] as Set
        detached.becameUnreachable() == [2] as Set
        detached.lifetimeEnded() == [] as Set
        releasedAndDetached.becameUnreachable() == [] as Set
        releasedAndDetached.lifetimeEnded() == [2] as Set
    }

    def "equal snapshots compared give no change"() {
        given:
        def before = conclusive(TREE, TREE_OBJECTS, [1])
        def after = conclusive(TREE, TREE_OBJECTS, [1])

        when:
        def change = ReachabilityAnalyzer.compare(before, after)

        then:
        change.unchanged()
        change.stayedReachable() == [1, 2, 3, 4, 5, 6] as Set
        change.becameReachable() == [] as Set
        change.becameUnreachable() == [] as Set
        change.lifetimeEnded() == [] as Set
        change.appeared() == [] as Set
        change.disappeared() == [] as Set
    }

    def "categories of a comparison never overlap"() {
        given:
        def before = conclusive(LIST, [
            1: live(1, [next: at(2)]),
            2: live(2, [next: NULL]),
            3: live(3, [next: NULL]),
            4: live(4, [next: NULL])], [1, 3])
        def after = conclusive(LIST, [
            1: live(1, [next: at(3)]),
            2: live(2, [next: NULL]),
            3: live(3, [next: NULL]),
            4: freed(4, [next: NULL]),
            5: live(5, [next: NULL])], [1, 3])

        when:
        def change = ReachabilityAnalyzer.compare(before, after)
        def categories = [change.becameReachable(), change.becameUnreachable(),
                          change.lifetimeEnded(), change.appeared(), change.disappeared()]

        then:
        change.becameReachable() == [] as Set
        change.becameUnreachable() == [2] as Set
        change.lifetimeEnded() == [4] as Set
        change.appeared() == [5] as Set
        change.disappeared() == [] as Set
        categories.sum { it.size() } == categories.flatten().unique().size()
        categories.every { !(it.any { element -> change.stayedReachable().contains(element) }) }
        change.stayedReachable() == [1, 3] as Set
    }

    def "a comparison does not depend on the map order of either snapshot"() {
        given:
        def forward = new LinkedHashMap<Integer, MemoryObject>()
        forward.put(1, live(1, [next: at(2)]))
        forward.put(2, live(2, [next: NULL]))
        def backward = new LinkedHashMap<Integer, MemoryObject>()
        backward.put(2, live(2, [next: NULL]))
        backward.put(1, live(1, [next: at(2)]))
        def after = conclusive(LIST, [1: live(1, [next: NULL]), 2: live(2, [next: NULL])], [1])

        expect:
        ReachabilityAnalyzer.compare(conclusive(LIST, forward, [1]), after) ==
            ReachabilityAnalyzer.compare(conclusive(LIST, backward, [1]), after)
    }

    private static MappingResult relinkedTail() {
        new AddressMapper("head", "inspect", LIST).processPath([
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Constraint("head.next != NULL"),
            new PathOperation.Assign("node", "head.next"),
            new PathOperation.Assign("head.next", "NULL"),
            new PathOperation.Deref("node.value")],
            [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
             RUNTIME_PATH_OPERATION, TARGET_OPERATION])
    }

    private static ReachabilityAnalyzer.Snapshot.Conclusive conclusive(
            StructureModel structure, Map<Integer, MemoryObject> objects, Collection<Integer> roots) {
        def result = ReachabilityAnalyzer.analyse(structure, objects, roots)
        assert result instanceof ReachabilityAnalyzer.Snapshot.Conclusive : result
        result
    }

    private static PointerValue at(int address) {
        new PointerValue.KnownPtr(address)
    }

    private static MemoryObject live(int address, Map<String, PointerValue> fields = [:]) {
        new MemoryObject(address, MemoryOrigin.HEAP, AllocationFamily.MALLOC,
            LifetimeState.LIVE, null, true, fields, Map.of())
    }

    private static MemoryObject leaf(int address) {
        live(address, [left: NULL, right: NULL])
    }

    private static MemoryObject freed(int address, Map<String, PointerValue> fields = [:]) {
        live(address, fields).expire(LifetimeEndReason.DEALLOCATED)
    }
}
