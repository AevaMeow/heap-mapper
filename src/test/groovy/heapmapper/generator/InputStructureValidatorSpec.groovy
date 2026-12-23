package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.model.AllocationFamily
import heapmapper.model.FieldModel
import heapmapper.model.LifetimeState
import heapmapper.model.MappingResult
import heapmapper.model.MemoryObject
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.reachability.ReachabilityAnalyzer
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT
import static heapmapper.generator.GeneratedTestDataException.Reason
import static heapmapper.generator.TestDataGenerationResult.FailureReason
import static heapmapper.generator.TestDataGenerationResult.Status
import static heapmapper.reachability.ReachabilityAnalyzer.UndeterminedReason.ABSENT
import static heapmapper.reachability.ReachabilityAnalyzer.UndeterminedReason.UNKNOWN

class InputStructureValidatorSpec extends Specification {

    private static final PointerValue NULL = new PointerValue.NullPtr()

    private static final OperationPhase INITIAL = INITIAL_STATE_CONSTRAINT
    private static final OperationPhase RUNTIME = RUNTIME_PATH_OPERATION
    private static final OperationPhase TARGET = TARGET_OPERATION

    private static final StructureModel NODE = StructureModel.defaultNode()
    private static final StructureModel PAIR = new StructureModel("Pair", [
            FieldModel.intField("value"),
            FieldModel.pointerField("next", "Pair"),
            FieldModel.pointerField("prev", "Pair")])
    private static final StructureModel TREE = new StructureModel("Tree", [
            FieldModel.intField("value"),
            FieldModel.pointerField("left", "Tree"),
            FieldModel.pointerField("right", "Tree")])

    private static final ExtractedPath SINGLE = path(NODE, [
            con("p != NULL"), deref("p.key")], [INITIAL, TARGET])
    private static final ExtractedPath LIST = path(NODE, [
            con("p != NULL"), assign("second", "p.next"), assign("third", "second.next"),
            con("third.key == 9"), deref("third.key")],
            [INITIAL, RUNTIME, RUNTIME, RUNTIME, TARGET])
    private static final ExtractedPath DOUBLY = path(PAIR, [
            con("p != NULL"), assign("second", "p.next"), con("second != NULL"),
            con("second.prev == p"), con("second.next == NULL"), deref("second.value")],
            [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])
    private static final ExtractedPath TREE_PATH = path(TREE, [
            con("p != NULL"), con("p.left != NULL"), con("p.right != NULL"),
            con("p.left != p.right"), deref("p.value")],
            [INITIAL, INITIAL, INITIAL, INITIAL, TARGET])
    private static final ExtractedPath SHARED = path(TREE, [
            con("p != NULL"), con("p.left != NULL"), con("p.right == p.left"),
            deref("p.value")], [INITIAL, INITIAL, INITIAL, TARGET])
    private static final ExtractedPath SELF = path(NODE, [
            con("p != NULL"), con("p.next == p"), deref("p.key")], [INITIAL, INITIAL, TARGET])
    private static final ExtractedPath CYCLE = path(NODE, [
            con("p != NULL"), assign("second", "p.next"), con("second.next == p"),
            deref("second.key")], [INITIAL, RUNTIME, RUNTIME, TARGET])

    private static final List<Map> SHAPES = [
            [label: "single object", path: SINGLE, objects: 1,
             links: ["object_1.next": "DEFAULT"]],
            [label: "singly linked list", path: LIST, objects: 3,
             links: ["object_1.next": "object_2", "object_2.next": "object_3",
                     "object_3.next": "DEFAULT"]],
            [label: "doubly linked list", path: DOUBLY, objects: 2,
             links: ["object_1.next": "object_2", "object_1.prev": "DEFAULT",
                     "object_2.next": "NULL", "object_2.prev": "object_1"]],
            [label: "binary tree", path: TREE_PATH, objects: 3,
             links: ["object_1.left": "object_2", "object_1.right": "object_3",
                     "object_2.left": "DEFAULT", "object_2.right": "DEFAULT",
                     "object_3.left": "DEFAULT", "object_3.right": "DEFAULT"]],
            [label: "tree with a shared child", path: SHARED, objects: 2,
             links: ["object_1.left": "object_2", "object_1.right": "object_2",
                     "object_2.left": "DEFAULT", "object_2.right": "DEFAULT"]],
            [label: "self-reference", path: SELF, objects: 1,
             links: ["object_1.next": "object_1"]],
            [label: "two-object cycle", path: CYCLE, objects: 2,
             links: ["object_1.next": "object_2", "object_2.next": "object_1"]]
    ]

    private static final ExtractedPath SIMPLE = path(NODE, [
            con("p != NULL"), deref("p.key")], [INITIAL, TARGET])

    def "a correct #label passes both structural checks and keeps its links"() {
        given:
        def validator = new GeneratedTestDataValidator()

        when:
        def result = new GeneratedTestDataGenerator().generate(shape.path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        def data = success.testData()
        reference(data.root()).objectId() == "object_1"
        data.objects().size() == shape.objects
        generatedLinks(data) == shape.links
        entryLinks(success) == shape.links

        when:
        validator.validateStructure(data)

        then:
        noExceptionThrown()

        when:
        validator.validate(data, shape.path, success.mapping())

        then:
        noExceptionThrown()

        and:
        def entry = ReachabilityAnalyzer.analyse(data.structure(),
                success.mapping().inputStructure(), [success.mapping().env()["p"]])
        entry instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        entry.reachable() == success.mapping().inputStructure().keySet()
        entry.unreachable().isEmpty()
        entry.expired().isEmpty()
        supportedLinks(success.mapping().inputStructure().values())
        supportedLinks(success.mapping().objects().values())

    where:
    label << SHAPES*.label
    shape << SHAPES
    }

    def "an empty structure with a NULL root has nothing to check and invents nothing"() {
        given:
        def path = path(NODE, [con("p == NULL"), deref("p.key")], [INITIAL, TARGET])
        def validator = new GeneratedTestDataValidator()

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.testData().root() instanceof GeneratedTestData.NullPointer
        success.testData().objects().isEmpty()
        success.mapping().inputStructure().isEmpty()

        when:
        validator.validateStructure(success.testData())

        then:
        noExceptionThrown()
    }

    def "a NULL root with an input object is rejected as an independent object"() {
        when:
        new GeneratedTestDataBuilder().build(SIMPLE, typedMapping(NODE, [1: node(1)], NULL))

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNREACHABLE_INPUT_OBJECT
        error.message.contains("independent input objects")
        error.message.contains("[1]")
    }

    def "input objects outside the component of the root are proven unreachable when every reachable link is known"() {
        given:
        def forest = [1: node(1, [next: at(2)]), 2: node(2, [next: NULL]),
                      3: node(3, [next: at(4)]), 4: node(4)]

        when:
        InputStructureValidator.validateEntryStructure(typedMapping(NODE, forest, at(1)), 1)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNREACHABLE_INPUT_OBJECT
        error.message.contains("[3, 4]")
        error.message.contains("not reachable from the entry pointer")

        when:
        InputStructureValidator.validateEntryStructure(
                typedMapping(NODE, [1: forest[1], 2: forest[2]], at(1)), 1)

        then:
        noExceptionThrown()
    }

    def "a root address that is not an input object is not a complete input address"() {
        when:
        new GeneratedTestDataBuilder().build(SIMPLE, typedMapping(NODE, [2: node(2)], at(1)))

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNRESOLVED_INPUT_ADDRESS
        error.message.contains("input object: 1")
    }

    def "a reference to an address outside the input objects is not a complete input address"() {
        when:
        InputStructureValidator.validateEntryStructure(
                typedMapping(NODE, [1: node(1, [next: at(99)])], at(1)), 1)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNRESOLVED_INPUT_ADDRESS
        error.message.contains("[99]")
    }

    def "an object that only a link with a #kind could reach is insufficient information, not a proven unreachability"() {
        given:
        def entry = objects

        when:
        def snapshot = ReachabilityAnalyzer.analyse(NODE, entry, [1])

        then:
        snapshot instanceof ReachabilityAnalyzer.Snapshot.Inconclusive
        snapshot.missing().isEmpty()
        snapshot.reachable() == [1] as Set
        snapshot.undetermined() == [new ReachabilityAnalyzer.UndeterminedLink(1, "next", reason)] as Set

        when:
        new GeneratedTestDataBuilder().build(SIMPLE, typedMapping(NODE, entry, at(1)))

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.MISSING_POINTER_RELATION
        error.message.contains("[2]")
        error.message.contains("1.next/" + reason)
        !error.message.contains("not reachable from the entry pointer")

        when:
        def outcome = FailureReason.valueOf(error.reasonCode())

        then:
        outcome == FailureReason.MISSING_POINTER_RELATION
        outcome.status() == Status.INCOMPLETE_INITIAL_STATE
        outcome.status() != Status.UNSAT

        where:
        kind                 | objects                                                        | reason
        "missing entry"      | [1: node(1), 2: node(2)]                                       | ABSENT
        "stored unknown value" | [1: node(1, [next: new PointerValue.UnknownPtr()]), 2: node(2)] | UNKNOWN
    }

    def "the generator separates #label through the real mapper without reporting UNSAT"() {
        when:
        def result = new GeneratedTestDataGenerator().generate(path(NODE, operations, phases))

        then:
        result instanceof TestDataGenerationResult.Failure
        def failure = (TestDataGenerationResult.Failure) result
        failure.reason() == FailureReason.valueOf(reason)
        failure.status() == status
        failure.diagnostic().contains(fragment)

        where:
        label                              | operations                                                                  | phases                   | reason                    | status                      | fragment
        "an independently resolved second pointer" | [con("p != NULL"), declare("u", "unknown"), deref("u.key")]           | [INITIAL, RUNTIME, TARGET] | "MISSING_POINTER_RELATION" | Status.INCOMPLETE_INITIAL_STATE | "undetermined links: [1.next/ABSENT]"
        "an object proven to be detached"  | [con("p != NULL"), con("p.next == NULL"), declare("u", "unknown"), deref("u.key")] | [INITIAL, INITIAL, RUNTIME, TARGET] | "UNREACHABLE_INPUT_OBJECT" | Status.INVALID_WITNESS | "not reachable from the entry pointer: [2]"
    }

    def "an object that only an undetermined link could reach becomes provably unreachable once the link is known"() {
        given:
        def detached = [1: node(1, [next: NULL]), 2: node(2)]

        when:
        InputStructureValidator.validateEntryStructure(typedMapping(NODE, detached, at(1)), 1)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNREACHABLE_INPUT_OBJECT
        error.message.contains("[2]")

        when:
        InputStructureValidator.validateEntryStructure(
                typedMapping(NODE, [1: node(1, [next: at(2)]), 2: node(2)], at(1)), 1)

        then:
        noExceptionThrown()
    }

    def "an undeclared #kind field of the entry structure is an incomplete initial state"() {
        when:
        InputStructureValidator.validateEntryStructure(
                typedMapping(NODE, [1: node(1, links, scalars)], at(1)), 1)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.INCOMPLETE_INITIAL_STATE
        error.message.contains(name)

        where:
        kind     | links        | scalars    | name
        "pointer" | [prev: NULL] | [:]        | "prev of object 1"
        "scalar"  | [:]          | [other: 1] | "other of object 1"
    }

    def "an object without type information outside the input is an unsupported replay scope, not a structure defect"() {
        given:
        def entry = [1: node(1)]
        def mapping = new MappingResult([1: entry[1], 5: MemoryObject.unknownOrigin(5)], entry,
                [p: at(1)], ["p != NULL"], "inspect", "p", NODE, ResultStatus.SAFE, null, "", null)

        when:
        InputStructureValidator.validateEntryStructure(mapping, 1)

        then:
        noExceptionThrown()

        when:
        new GeneratedTestDataBuilder().build(SIMPLE, mapping)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNRESOLVED_INPUT_ADDRESS
        error.message.contains("outside the input-address set")
    }

    def "an input object without type information is rejected by the model before any structural check"() {
        when:
        new MemoryObject(1, MemoryOrigin.UNKNOWN, AllocationFamily.UNKNOWN,
                LifetimeState.LIVE, null, true, [:], [:])

        then:
        thrown(IllegalArgumentException)
    }

    def "a repeated generated object id is an inconsistent identity"() {
        given:
        def data = generate(LIST).testData()
        def objects = data.objects()

        when:
        new GeneratedTestDataValidator().validateStructure(replaceObjects(data, [objects[0], objects[0], objects[2]]))

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.INCONSISTENT_OBJECT_IDENTITY
    }

    def "the entry check accepts an absent declared field and the final check requires it"() {
        given:
        def data = new GeneratedTestDataBuilder().build(SIMPLE, typedMapping(NODE, [1: node(1)], at(1)))
        def object = data.objects().first()

        expect:
        object.pointerFields()["next"] == new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)
        object.scalarFields()["key"] == new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)

        when:
        new GeneratedTestDataValidator().validateStructure(replaceObjects(data,
                [new GeneratedTestData.HeapObject(object.id(), object.structureType(),
                        object.scalarFields(), [:])]))

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.INCOMPLETE_INITIAL_STATE
    }

    def "a generated object that no link reaches is unreachable wherever it is listed"() {
        given:
        def data = generate(LIST).testData()
        def orphan = new GeneratedTestData.HeapObject("object_9", "Node",
                [key: new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)],
                [next: new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)])

        when:
        new GeneratedTestDataValidator().validateStructure(replaceObjects(data, [orphan] + data.objects()))

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNREACHABLE_INPUT_OBJECT
        error.message.contains("[object_9]")

        when:
        new GeneratedTestDataValidator().validateStructure(replaceObjects(data, data.objects() + [orphan]))

        then:
        def again = thrown(GeneratedTestDataException)
        again.reason() == Reason.UNREACHABLE_INPUT_OBJECT
        again.message == error.message
    }

    def "a root that references an absent object is a dangling reference"() {
        given:
        def source = generate(SINGLE).testData()
        def data = new GeneratedTestData(source.rootVariable(), source.targetFunction(),
                new GeneratedTestData.ObjectReference("object_404", BACKEND_WITNESS),
                source.structure(), source.objects(), source.metadata())

        when:
        new GeneratedTestDataValidator().validateStructure(data)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.DANGLING_INPUT_REFERENCE
    }

    def "an explicit NULL witness replaced by an unconstrained default is rejected"() {
        given:
        def mapping = typedMapping(NODE, [1: node(1, [next: NULL])], at(1), ["p != NULL"])
        def data = new GeneratedTestDataBuilder().build(SIMPLE, mapping)
        def object = data.objects().first()

        expect:
        object.pointerFields()["next"] == new GeneratedTestData.NullPointer(BACKEND_WITNESS)

        when:
        new GeneratedTestDataValidator().validate(replaceObjects(data,
                [new GeneratedTestData.HeapObject(object.id(), object.structureType(),
                        object.scalarFields(),
                        [next: new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)])]),
                SIMPLE, mapping)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.BACKEND_RESULT_MISMATCH
        error.message.contains("object_1 field next")
    }

    def "an absent witness presented as #label is rejected"() {
        given:
        def success = generate(SINGLE)
        def object = success.testData().objects().first()

        when:
        new GeneratedTestDataValidator().validate(replaceObjects(success.testData(),
                [new GeneratedTestData.HeapObject(object.id(), object.structureType(),
                        scalars(object), pointers(object))]),
                SIMPLE, success.mapping())

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.BACKEND_RESULT_MISMATCH
        error.message.contains(field)

        where:
        label              | scalars                                                            | pointers                                                             | field
        "a NULL witness"   | { o -> o.scalarFields() }                                         | { o -> [next: new GeneratedTestData.NullPointer(BACKEND_WITNESS)] }  | "object_1 field next"
        "a scalar witness" | { o -> [key: new GeneratedTestData.ScalarValue(0, BACKEND_WITNESS)] } | { o -> o.pointerFields() }                                      | "object_1 field key"
    }

    def "a link redirected to another object is rejected against the entry structure"() {
        given:
        def success = generate(TREE_PATH)
        def data = success.testData()
        def root = data.objects().first()
        def redirected = replaceObjects(data, [new GeneratedTestData.HeapObject(root.id(),
                root.structureType(), root.scalarFields(),
                [left: root.pointerFields()["left"], right: root.pointerFields()["left"]])]
                + data.objects().tail())

        when:
        InputStructureValidator.validateEntryConsistency(redirected, success.mapping())

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.BACKEND_RESULT_MISMATCH
        error.message.contains("object_1 field right")

        when:
        new GeneratedTestDataValidator().validate(redirected, TREE_PATH, success.mapping())

        then:
        def orphaned = thrown(GeneratedTestDataException)
        orphaned.reason() == Reason.UNREACHABLE_INPUT_OBJECT
        orphaned.message.contains("[object_3]")
    }

    def "object identities permuted against the entry structure are rejected"() {
        given:
        def success = generate(LIST)
        def data = success.testData()
        def witness = new LinkedHashMap<>(data.metadata().witnessPseudoAddresses())
        def swapped = witness[data.objects()[1].id()]
        witness[data.objects()[1].id()] = witness[data.objects()[2].id()]
        witness[data.objects()[2].id()] = swapped
        def permuted = new GeneratedTestData(data.rootVariable(), data.targetFunction(), data.root(),
                data.structure(), data.objects(), new GeneratedTestData.GenerationMetadata(
                data.metadata().replayStatus(), data.metadata().replayViolationKind(),
                data.metadata().terminalOperationIndex(), witness, data.metadata().operationProvenance()))

        when:
        InputStructureValidator.validateEntryConsistency(permuted, success.mapping())

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.BACKEND_RESULT_MISMATCH
        error.message.contains("object_1 field next")

        when:
        InputStructureValidator.validateEntryConsistency(data, success.mapping())

        then:
        noExceptionThrown()
    }

    def "an undetermined field takes the default NULL only when the path needs no relation on it"() {
        given:
        def loadOnly = path(NODE, [con("p != NULL"), deref("p.next")], [INITIAL, TARGET])
        def relationPath = path(NODE, [con("p != NULL"), con("p.next != NULL"), deref("p.key")],
                [INITIAL, INITIAL, TARGET])
        def relation = typedMapping(NODE, [1: node(1)], at(1), ["p != NULL", "p.next != NULL"])

        when:
        def loaded = generate(loadOnly)

        then:
        loaded.testData().objects().first().pointerFields()["next"] ==
                new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)

        when:
        def data = new GeneratedTestDataBuilder().build(relationPath, relation)

        then:
        data.objects().first().pointerFields()["next"] ==
                new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)

        when:
        new GeneratedTestDataValidator().validate(data, relationPath, relation)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.MISSING_POINTER_RELATION
        error.message.contains("p.next")
    }

    def "an uninitialized local pointer used before the target stops the replay before any input is built"() {
        when:
        def result = new GeneratedTestDataGenerator().generate(path(NODE, [
                con("p != NULL"), declare("q", "uninitialized"), deref("q.key"), deref("p.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET]))

        then:
        result.status() == Status.INCOMPLETE_INITIAL_STATE
        ((TestDataGenerationResult.Failure) result).reason() == FailureReason.INCOMPLETE_INITIAL_STATE
    }

    def "an unknown pointer value stays an unconstrained default and is never a witness"() {
        given:
        def mapping = typedMapping(NODE,
                [1: node(1, [next: new PointerValue.UnknownPtr()])], at(1), ["p != NULL"])
        def data = new GeneratedTestDataBuilder().build(SIMPLE, mapping)

        expect:
        data.objects().first().pointerFields()["next"] ==
                new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)

        when:
        new GeneratedTestDataValidator().validate(data, SIMPLE, mapping)

        then:
        noExceptionThrown()
    }

    def "an uninitialized pointer field is refused as an unsupported pointer state and is never read as NULL"() {
        given:
        def uninitialized = typedMapping(NODE,
                [1: node(1, [next: new PointerValue.UninitializedPtr()])], at(1), ["p != NULL"])
        def absent = typedMapping(NODE, [1: node(1)], at(1), ["p != NULL"])
        def data = new GeneratedTestData("p", "inspect",
                new GeneratedTestData.ObjectReference("object_1", BACKEND_WITNESS), NODE,
                [new GeneratedTestData.HeapObject("object_1", "Node",
                        [key: new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)],
                        [next: new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)])],
                new GeneratedTestData.GenerationMetadata(ResultStatus.SAFE, null, null,
                        [object_1: 1], []))

        when:
        InputStructureValidator.validateEntryStructure(uninitialized, 1)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNSUPPORTED_POINTER_STATE
        error.message.contains("uninitialized pointer")
        error.message.contains("object 1 field next")
        FailureReason.valueOf(error.reasonCode()).status() == Status.UNSUPPORTED_SEMANTICS

        when:
        new GeneratedTestDataBuilder().build(SIMPLE, uninitialized)

        then:
        def built = thrown(GeneratedTestDataException)
        built.reason() == Reason.UNSUPPORTED_POINTER_STATE

        when:
        InputStructureValidator.validateEntryConsistency(data, uninitialized)

        then:
        def checked = thrown(GeneratedTestDataException)
        checked.reason() == Reason.UNSUPPORTED_POINTER_STATE

        when:
        InputStructureValidator.validateEntryConsistency(data, absent)

        then:
        noExceptionThrown()
    }

    def "a local pointer that is uninitialized only until it is assigned #source is generated"() {
        given:
        def path = path(NODE, [con("p != NULL"), declare("x", "uninitialized"), assign("x", source), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().variables().values().every { !(it instanceof PointerValue.UninitializedPtr) }
        reference(success.testData().root()).objectId() == "object_1"
        generatedLinks(success.testData()) == links
        success.testData().objects().size() == count

        when:
        new GeneratedTestDataValidator().validate(success.testData(), path, success.mapping())

        then:
        noExceptionThrown()

        where:
        source   | count | links
        "p"      | 1     | ["object_1.next": "DEFAULT"]
        "p.next" | 2     | ["object_1.next": "object_2", "object_2.next": "DEFAULT"]
    }

    def "the generated input is the entry structure although the path frees an input object"() {
        given:
        def path = path(NODE, [con("p != NULL"), assign("second", "p.next"), con("second != NULL"),
                con("second.key == 42"), new PathOperation.Free("second"), deref("second.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def success = generate(path)

        then:
        success.mapping().status() == ResultStatus.VIOLATION
        success.mapping().object(2).lifetime() == LifetimeState.EXPIRED
        success.mapping().inputStructure()[2].lifetime() == LifetimeState.LIVE
        success.testData().objects().size() == 2
        success.testData().objects()[1].scalarFields()["key"].value() == 42

        when:
        new GeneratedTestDataValidator().validate(success.testData(), path, success.mapping())

        then:
        noExceptionThrown()
    }

    def "the generated input is the entry structure although the path stores a field"() {
        given:
        def path = path(NODE, [con("p != NULL"), assign("p.next", "p"), deref("p.key")],
                [INITIAL, RUNTIME, TARGET])

        when:
        def success = generate(path)

        then:
        success.mapping().object(1).pointerFields() == [next: new PointerValue.KnownPtr(1)]
        success.mapping().inputStructure()[1].pointerFields().isEmpty()
        success.testData().objects().first().pointerFields()["next"] ==
                new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)

        when:
        new GeneratedTestDataValidator().validate(success.testData(), path, success.mapping())

        then:
        noExceptionThrown()
    }

    def "repeated generation and repeated validation of one result are stable and leave the snapshots alone"() {
        given:
        def generator = new GeneratedTestDataGenerator()
        def validator = new GeneratedTestDataValidator()
        def first = generator.generate(DOUBLY)
        def second = generator.generate(DOUBLY)
        def entry = first.mapping().inputStructure()
        def entryBefore = entry.values().toList()
        def currentBefore = first.mapping().objects().values().toList()

        expect:
        first.testData() == second.testData()
        entry == second.mapping().inputStructure()

        when:
        validator.validate(first.testData(), DOUBLY, first.mapping())
        validator.validate(first.testData(), DOUBLY, first.mapping())
        validator.validateStructure(first.testData())
        validator.validateStructure(first.testData())
        generator.generate(DOUBLY)

        then:
        noExceptionThrown()
        first.mapping().inputStructure().is(entry)
        entry.values().toList() == entryBefore
        first.mapping().objects().values().toList() == currentBefore
        first.testData() == second.testData()
    }

    def "the verdict for #label does not depend on the order of the entry map"() {
        given:
        def forward = new LinkedHashMap(objects)
        def orders = [forward, reversed(forward), new HashMap(forward)]

        when:
        def verdicts = orders.collect { order ->
            try {
                InputStructureValidator.validateEntryStructure(typedMapping(NODE, order, at(1)), 1)
                null
            } catch (GeneratedTestDataException error) {
                error.reason().name() + ": " + error.message
            }
        }

        then:
        verdicts.every { it == verdicts.first() }
        (reason == null && verdicts.first() == null)
                || (verdicts.first().startsWith(reason + ": ") && verdicts.first().contains(fragment))

        where:
        label                      | objects                                                       | reason                     | fragment
        "proven unreachability"    | [1: node(1, [next: at(2)]), 2: node(2, [next: NULL]),
                                     3: node(3, [next: at(4)]), 4: node(4)]                       | "UNREACHABLE_INPUT_OBJECT" | "[3, 4]"
        "insufficient information" | [1: node(1, [next: at(2)]), 2: node(2),
                                     3: node(3, [next: at(4)]), 4: node(4)]                       | "MISSING_POINTER_RELATION" | "2.next/ABSENT"
        "a fully linked structure" | [1: node(1, [next: at(2)]), 2: node(2, [next: at(3)]), 3: node(3)] | null                       | null
    }

    def "the verdict does not depend on the order of the generated object list"() {
        given:
        def data = generate(LIST).testData()
        def objects = data.objects()
        def permutations = [[objects[2], objects[0], objects[1]], [objects[1], objects[2], objects[0]]]

        expect:
        permutations.every { order ->
            new GeneratedTestDataValidator().validateStructure(replaceObjects(data, order))
            true
        }
    }

    def "demonstration: a two-object list is checked from the mapper entry snapshot to the generated input"() {
        given:
        def path = path(NODE, [con("p != NULL"), assign("second", "p.next"), con("second != NULL"),
                con("second.key == 42"), deref("second.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, TARGET])
        def success = generate(path)
        def mapping = success.mapping()
        def head = mapping.env()["p"]

        expect:
        mapping.inputStructure()[head].pointerFields() == [next: new PointerValue.KnownPtr(2)]
        mapping.inputStructure()[head].scalarFields().isEmpty()
        mapping.inputStructure()[2].scalarFields() == [key: 42]
        mapping.inputStructure()[2].pointerFields().isEmpty()

        when:
        def entry = ReachabilityAnalyzer.analyse(mapping.structure(), mapping.inputStructure(), [head])

        then:
        entry instanceof ReachabilityAnalyzer.Snapshot.Conclusive
        entry.roots() == [head] as Set
        entry.reachable() == [1, 2] as Set
        entry.unreachable().isEmpty()

        when:
        def data = success.testData()

        then:
        reference(data.root()).objectId() == "object_1"
        data.objects().size() == 2
        generatedLinks(data) == ["object_1.next": "object_2", "object_2.next": "DEFAULT"]
        data.objects()[1].scalarFields()["key"] == new GeneratedTestData.ScalarValue(42, BACKEND_WITNESS)

        when:
        new GeneratedTestDataValidator().validate(data, path, mapping)

        then:
        noExceptionThrown()
    }

    private static TestDataGenerationResult.Success generate(ExtractedPath path) {
        def result = new GeneratedTestDataGenerator().generate(path)
        assert result instanceof TestDataGenerationResult.Success: result
        result as TestDataGenerationResult.Success
    }

    private static GeneratedTestData replaceObjects(GeneratedTestData source, List<GeneratedTestData.HeapObject> objects) {
        new GeneratedTestData(source.rootVariable(), source.targetFunction(), source.root(),
                source.structure(), objects, source.metadata())
    }

    private static GeneratedTestData.ObjectReference reference(GeneratedTestData.PointerValue value) {
        assert value instanceof GeneratedTestData.ObjectReference
        value as GeneratedTestData.ObjectReference
    }

    private static Map<String, String> generatedLinks(GeneratedTestData data) {
        def result = [:]
        data.objects().each { object ->
            object.pointerFields().each { field, value ->
                result["${object.id()}.$field".toString()] = value instanceof GeneratedTestData.ObjectReference
                        ? value.objectId() : value.origin() == BACKEND_WITNESS ? "NULL" : "DEFAULT"
            }
        }
        result
    }

    private static Map<String, String> entryLinks(TestDataGenerationResult.Success success) {
        def witness = success.testData().metadata().witnessPseudoAddresses()
        def identifiers = witness.collectEntries { id, address -> [(address): id] }
        def entry = success.mapping().inputStructure()
        def result = [:]
        witness.each { id, address ->
            success.mapping().structure().pointerFields().each { field ->
                def link = entry[address].pointerFields()[field.name()]
                result["$id.${field.name()}".toString()] = link instanceof PointerValue.KnownPtr
                        ? identifiers[link.address()] : link instanceof PointerValue.NullPtr ? "NULL" : "DEFAULT"
            }
        }
        result
    }

    private static MemoryObject node(int address, Map<String, PointerValue> links = [:], Map<String, Integer> scalars = [:]) {
        def object = MemoryObject.heap(address, AllocationFamily.MALLOC, true)
        links.each { field, value -> object = object.withPointerField(field, value) }
        scalars.each { field, value -> object = object.withScalarField(field, value) }
        object
    }

    private static Map reversed(Map source) {
        def result = new LinkedHashMap()
        source.keySet().toList().reverse().each { result.put(it, source[it]) }
        result
    }

    private static PointerValue.KnownPtr at(int address) {
        new PointerValue.KnownPtr(address)
    }

    private static MappingResult typedMapping(
            StructureModel structure,
            Map<Integer, MemoryObject> entry,
            PointerValue root,
            List<String> constraints = []) {
        new MappingResult(entry, entry, [p: root], constraints, "inspect", "p", structure,
                ResultStatus.SAFE, null, "", null)
    }

    private static ExtractedPath path(
            StructureModel structure,
            List<PathOperation> operations,
            List<OperationPhase> phases) {
        assert operations.size() == phases.size()
        def document = new PathDocument(structure, "p", "inspect", operations)
        def provenance = phases.withIndex().collect { phase, index ->
            new OperationProvenance(
                    index as int,
                    phase,
                    new SourceLocation("fixture.c", index + 1, 1),
                    "inspect",
                    ["node:${index}".toString()],
                    operations[index].toString(),
                    "test operation ${index}".toString())
        }
        new ExtractedPath(document, provenance)
    }

    private static PathOperation declare(String variable, String state) {
        new PathOperation.Declare(variable, state == "uninitialized"
                ? new PointerValue.UninitializedPtr() : new PointerValue.UnknownPtr())
    }

    private static boolean supportedLinks(Collection<MemoryObject> objects) {
        objects.every { object ->
            object.pointerFields().values().every {
                it instanceof PointerValue.NullPtr || it instanceof PointerValue.KnownPtr
            }
        }
    }

    private static PathOperation con(String value) { new PathOperation.Constraint(value) }
    private static PathOperation assign(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation deref(String value) { new PathOperation.Deref(value) }
}
