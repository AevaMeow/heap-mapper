package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.mapper.AddressMapper
import heapmapper.model.FieldKey
import heapmapper.model.FieldModel
import heapmapper.model.MappingResult
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.model.ViolationKind
import spock.lang.Specification

import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT
import static heapmapper.generator.TestDataGenerationResult.Status

class GeneratedTestDataSpec extends Specification {

    private static final StructureModel NODE = StructureModel.defaultNode()

    def "materializes a NULL root without inventing objects"() {
        given:
        def path = path([
            con("p == NULL"),
            deref("p.key")
        ], [initial(), target()])

        when:
        def result = generate(path)

        then:
        result.testData().root() instanceof GeneratedTestData.NullPointer
        result.testData().objects().isEmpty()
        result.mapping().status() == ResultStatus.VIOLATION
        result.mapping().violationKind() == ViolationKind.NULL_DEREFERENCE
    }

    def "materializes one fully initialized input object"() {
        given:
        def path = path([con("p != NULL"), deref("p.key")], [initial(), target()])

        when:
        def data = generate(path).testData()

        then:
        reference(data.root()).objectId() == "object_1"
        data.targetFunction() == "inspect"
        data.objects()*.id() == ["object_1"]
        data.objects()[0].scalarFields()["key"] ==
            new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)
        data.objects()[0].pointerFields()["next"] ==
            new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)
    }

    def "materializes two linked objects and scalar value through local alias"() {
        given:
        def path = twoNodePath()

        when:
        def data = generate(path).testData()

        then:
        data.objects()*.id() == ["object_1", "object_2"]
        reference(data.objects()[0].pointerFields()["next"]).objectId() == "object_2"
        data.objects()[1].scalarFields()["key"] ==
            new GeneratedTestData.ScalarValue(42, BACKEND_WITNESS)
        data.objects()[1].pointerFields()["next"] ==
            new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)
    }

    def "materializes a three-object chain in canonical traversal order"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("second", "p.next"),
            assign("third", "second.next"),
            con("third.key == 9"),
            deref("third.key")
        ], [initial(), runtime(), runtime(), runtime(), target()])

        when:
        def data = generate(path).testData()

        then:
        data.objects()*.id() == ["object_1", "object_2", "object_3"]
        reference(data.objects()[0].pointerFields()["next"]).objectId() == "object_2"
        reference(data.objects()[1].pointerFields()["next"]).objectId() == "object_3"
        data.objects()[2].scalarFields()["key"].value() == 9
    }

    def "materializes multiple scalar fields and defaults only unconstrained values"() {
        given:
        def structure = new StructureModel("Pair", [
            FieldModel.intField("first"),
            FieldModel.intField("second"),
            FieldModel.pointerField("next", "Pair")
        ])
        def path = path([
            con("p != NULL"),
            con("p.second == 8"),
            deref("p.first")
        ], [initial(), initial(), target()], structure)

        when:
        def object = generate(path).testData().objects().first()

        then:
        object.scalarFields()["first"] ==
            new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)
        object.scalarFields()["second"] ==
            new GeneratedTestData.ScalarValue(8, BACKEND_WITNESS)
        object.scalarFields().keySet().toList() == ["first", "second"]
        object.pointerFields().keySet().toList() == ["next"]
    }

    def "uses structure declaration order for multiple pointer fields"() {
        given:
        def tree = new StructureModel("Tree", [
            FieldModel.intField("value"),
            FieldModel.pointerField("left", "Tree"),
            FieldModel.pointerField("right", "Tree")
        ])
        def path = path([
            con("p != NULL"),
            con("p.left != NULL"),
            con("p.right != NULL"),
            con("p.left != p.right"),
            deref("p.value")
        ], [initial(), initial(), initial(), initial(), target()], tree)

        when:
        def data = generate(path).testData()

        then:
        data.objects()*.id() == ["object_1", "object_2", "object_3"]
        reference(data.objects()[0].pointerFields()["left"]).objectId() == "object_2"
        reference(data.objects()[0].pointerFields()["right"]).objectId() == "object_3"
    }

    def "preserves explicit NULL pointer relation"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.next == NULL"),
            deref("p.key")
        ], [initial(), initial(), target()])

        expect:
        generate(path).testData().objects()[0].pointerFields()["next"] ==
            new GeneratedTestData.NullPointer(BACKEND_WITNESS)
    }

    def "preserves pointer alias as one object identity"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("alias", "p"),
            con("alias == p"),
            deref("alias.key")
        ], [initial(), runtime(), runtime(), target()])

        when:
        def result = generate(path)

        then:
        result.testData().objects().size() == 1
        result.mapping().env()["p"] == result.mapping().env()["alias"]
    }

    def "preserves self-reference without duplicating object"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.next == p"),
            deref("p.key")
        ], [initial(), initial(), target()])

        when:
        def data = generate(path).testData()

        then:
        data.objects().size() == 1
        reference(data.objects()[0].pointerFields()["next"]).objectId() == "object_1"
    }

    def "preserves a two-object cycle"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("second", "p.next"),
            con("second.next == p"),
            deref("second.key")
        ], [initial(), runtime(), runtime(), target()])

        when:
        def data = generate(path).testData()

        then:
        data.objects().size() == 2
        reference(data.objects()[0].pointerFields()["next"]).objectId() == "object_2"
        reference(data.objects()[1].pointerFields()["next"]).objectId() == "object_1"
    }

    def "runtime free does not leak terminal lifetime into initial heap"() {
        given:
        def path = uafPath()

        when:
        def result = generate(path)
        def data = result.testData()

        then:
        result.mapping().status() == ResultStatus.VIOLATION
        result.mapping().nodeStates()[2] == "freed"
        data.objects()*.id() == ["object_1", "object_2"]
        reference(data.objects()[0].pointerFields()["next"]).objectId() == "object_2"
        data.objects()[1].scalarFields()["key"].value() == 42
        data.metadata().replayStatus() == ResultStatus.VIOLATION
        data.metadata().witnessPseudoAddresses().keySet() ==
            ["object_1", "object_2"] as Set
    }

    def "target free preserves a linked input heap and releases one object during replay"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("second", "p.next"),
            con("second != NULL"),
            deref("second.key"),
            new PathOperation.Free("second")
        ], [initial(), runtime(), runtime(), runtime(), target()])

        when:
        def result = generate(path)
        def data = result.testData()
        def secondAddress = result.mapping().env()["second"]

        then:
        result.mapping().status() == ResultStatus.SAFE
        result.mapping().nodeStates()[result.mapping().env()["p"]] == "allocated"
        result.mapping().nodeStates()[secondAddress] == "freed"
        data.objects()*.id() == ["object_1", "object_2"]
        reference(data.objects()[0].pointerFields()["next"]).objectId() == "object_2"
        reference(data.root()).objectId() == "object_1"
        data.metadata().replayStatus() == ResultStatus.SAFE
        data.metadata().terminalOperationIndex() == null
        data.metadata().witnessPseudoAddresses()["object_2"] == secondAddress
    }

    def "validator reproduces double free when free is the selected target"() {
        given:
        def path = path([
            con("p != NULL"),
            new PathOperation.Free("p"),
            new PathOperation.Free("p")
        ], [initial(), runtime(), target()])

        when:
        def result = generate(path)
        def data = result.testData()

        then:
        result.mapping().status() == ResultStatus.VIOLATION
        result.mapping().violationKind() == ViolationKind.DOUBLE_FREE
        result.mapping().terminalOperationIndex() == 2
        result.mapping().nodeStates()[result.mapping().env()["p"]] == "freed"
        data.objects()*.id() == ["object_1"]
        reference(data.root()).objectId() == "object_1"
        data.metadata().replayViolationKind() == ViolationKind.DOUBLE_FREE
        data.metadata().terminalOperationIndex() == 2
    }

    def "generates the entry structure for a runtime pointer-field store"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("p.next", "p"),
            deref("p.key")
        ], [initial(), runtime(), target()])

        when:
        def result = generate(path)

        then:
        result.testData().objects()*.id() == ["object_1"]
        result.testData().objects()[0].pointerFields()["next"] ==
            new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)
        result.mapping().status() == ResultStatus.SAFE
        result.mapping().memory() == [1: [:]]
        result.mapping().object(1).pointerFields() == [next: new PointerValue.KnownPtr(1)]
        result.testData().metadata().replayStatus() == ResultStatus.SAFE
    }

    def "keeps the value read before a runtime field store in the input only"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.next != NULL"),
            assign("p.next", "NULL"),
            deref("p.key")
        ], [initial(), initial(), runtime(), target()])

        when:
        def result = generate(path)

        then:
        result.testData().objects()*.id() == ["object_1", "object_2"]
        reference(result.testData().objects()[0].pointerFields()["next"]).objectId() == "object_2"
        result.mapping().inputStructure()[1].pointerFields() ==
            [next: new PointerValue.KnownPtr(2)]
        result.mapping().object(1).pointerFields() == [next: new PointerValue.NullPtr()]
        result.mapping().status() == ResultStatus.SAFE
    }

    def "generates the default scalar for a field overwritten at runtime"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("p.key", "42"),
            con("p.key == 42"),
            deref("p.key")
        ], [initial(), runtime(), runtime(), target()])

        when:
        def result = generate(path)

        then:
        result.testData().objects()[0].scalarFields()["key"] ==
            new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)
        result.mapping().object(1).scalarFields() == [key: 42]
        result.mapping().values() == [:]
        result.mapping().constraints() == ["p != NULL", "p.key == 42"]
        result.mapping().status() == ResultStatus.SAFE
    }

    def "generates the constrained scalar for a field stored later"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.key == 7"),
            assign("p.key", "9"),
            deref("p.key")
        ], [initial(), initial(), runtime(), target()])

        when:
        def result = generate(path)

        then:
        result.testData().objects()[0].scalarFields()["key"] ==
            new GeneratedTestData.ScalarValue(7, BACKEND_WITNESS)
        result.mapping().object(1).scalarFields() == [key: 9]
        result.mapping().values() == [new FieldKey(1, "key"): 7]
        result.mapping().status() == ResultStatus.SAFE
    }

    def "reports a violation through a field stored at runtime"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("p.next", "NULL"),
            assign("q", "p.next"),
            deref("q.key")
        ], [initial(), runtime(), runtime(), target()])

        when:
        def result = generate(path)

        then:
        result.testData().objects()*.id() == ["object_1"]
        result.mapping().status() == ResultStatus.VIOLATION
        result.mapping().violationKind() == ViolationKind.NULL_DEREFERENCE
        result.mapping().terminalOperationIndex() == 3
        result.testData().metadata().replayViolationKind() == ViolationKind.NULL_DEREFERENCE
        result.testData().metadata().terminalOperationIndex() == 3
    }

    def "regenerates the same input for a path with runtime field stores"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("p.next", "NULL"),
            assign("p.key", "5"),
            deref("p.key")
        ], [initial(), runtime(), runtime(), target()])

        when:
        def first = generate(path)
        def second = generate(path)

        then:
        first.testData() == second.testData()
        first.mapping().objects() == second.mapping().objects()
        first.mapping().inputStructure() == second.mapping().inputStructure()
        first.mapping().env() == second.mapping().env()
        first.testData().objects()[0].scalarFields()["key"] ==
            new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)
    }

    def "rejects runtime allocation before backend replay"() {
        given:
        def path = path([
            con("p != NULL"),
            new PathOperation.Malloc("allocated"),
            deref("p.key")
        ], [initial(), runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.UNSUPPORTED_SEMANTICS
        result.reasonCode() == "RUNTIME_ALLOCATION_UNSUPPORTED"
    }

    def "rejects runtime reassignment of root instead of projecting terminal root"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("p", "p.next"),
            deref("p.key")
        ], [initial(), runtime(), target()])

        expect:
        def result = new GeneratedTestDataGenerator().generate(path)
        result.status() == Status.UNSUPPORTED_SEMANTICS
        result.reasonCode() == "RUNTIME_ROOT_REASSIGNMENT_UNSUPPORTED"
    }

    def "rejects path without one final target operation"() {
        given:
        def missingTarget = path([con("p != NULL")], [initial()])
        def multipleTargets = path([
            con("p != NULL"), deref("p.key"), deref("p.key")
        ], [initial(), target(), target()])
        def unsupportedTarget = path([
            con("p != NULL"), assign("alias", "p")
        ], [initial(), target()])

        expect:
        new GeneratedTestDataGenerator().generate(missingTarget).reasonCode() ==
            "UNSUPPORTED_OPERATION_PHASE"
        new GeneratedTestDataGenerator().generate(multipleTargets).reasonCode() ==
            "UNSUPPORTED_OPERATION_PHASE"
        new GeneratedTestDataGenerator().generate(unsupportedTarget).reasonCode() ==
            "UNSUPPORTED_OPERATION_PHASE"
    }

    def "rejects initial phase after runtime phase"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("second", "p.next"),
            con("p.key == 1"),
            deref("p.key")
        ], [initial(), runtime(), initial(), target()])

        expect:
        new GeneratedTestDataGenerator().generate(path).reasonCode() ==
            "UNSUPPORTED_OPERATION_PHASE"
    }

    def "reports unsupported instead of false UNSAT for eager field-load alias refinement"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("second", "p.next"),
            con("second == p"),
            deref("second.key")
        ], [initial(), runtime(), runtime(), target()])

        expect:
        def result = new GeneratedTestDataGenerator().generate(path)
        result.status() == Status.UNSUPPORTED_SEMANTICS
        result.reasonCode() == "BACKEND_ALIAS_REFINEMENT_UNSUPPORTED"
        result.operationIndex() == 2
    }

    def "rejects equality after eager direct field materialization"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.next != NULL"),
            con("p.next == p"),
            deref("p.key")
        ], [initial(), initial(), initial(), target()])

        expect:
        def result = new GeneratedTestDataGenerator().generate(path)
        result.status() == Status.UNSUPPORTED_SEMANTICS
        result.reasonCode() == "BACKEND_ALIAS_REFINEMENT_UNSUPPORTED"
        result.operationIndex() == 2
    }

    def "propagates eager field-load origin through copied local aliases"() {
        given:
        def path = path([
            con("p != NULL"),
            assign("second", "p.next"),
            assign("alias", "second"),
            con("alias == p"),
            deref("alias.key")
        ], [initial(), runtime(), runtime(), runtime(), target()])

        expect:
        def result = new GeneratedTestDataGenerator().generate(path)
        result.status() == Status.UNSUPPORTED_SEMANTICS
        result.reasonCode() == "BACKEND_ALIAS_REFINEMENT_UNSUPPORTED"
        result.operationIndex() == 3
    }

    def "tracks materialization caused by equality of two unknown fields"() {
        given:
        def tree = new StructureModel("Tree", [
            FieldModel.intField("value"),
            FieldModel.pointerField("left", "Tree"),
            FieldModel.pointerField("right", "Tree")
        ])
        def path = path([
            con("p != NULL"),
            con("p.left == p.right"),
            con("p.left == p"),
            deref("p.value")
        ], [initial(), initial(), initial(), target()], tree)

        expect:
        def result = new GeneratedTestDataGenerator().generate(path)
        result.status() == Status.UNSUPPORTED_SEMANTICS
        result.reasonCode() == "BACKEND_ALIAS_REFINEMENT_UNSUPPORTED"
        result.operationIndex() == 2
    }

    def "returns UNSAT for conflicting scalar constraints"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.key == 1"),
            con("p.key == 2"),
            deref("p.key")
        ], [initial(), initial(), initial(), target()])

        expect:
        def result = new GeneratedTestDataGenerator().generate(path)
        result.status() == Status.UNSAT
        result.reasonCode() == "INFEASIBLE_PATH"
        result.operationIndex() == 2
        result.provenance() == path.provenance()[2]
    }

    def "returns UNSAT for conflicting pointer constraints"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.next == NULL"),
            con("p.next != NULL"),
            deref("p.key")
        ], [initial(), initial(), initial(), target()])

        expect:
        new GeneratedTestDataGenerator().generate(path).status() == Status.UNSAT
    }

    def "reports unsupported backend constraint without claiming UNSAT"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.key != 7"),
            deref("p.key")
        ], [initial(), initial(), target()])

        expect:
        def result = new GeneratedTestDataGenerator().generate(path)
        result.status() == Status.UNSUPPORTED_SEMANTICS
        result.reasonCode() == "UNSUPPORTED_CONSTRAINT"
        result.operationIndex() == 1
        result.provenance() == path.provenance()[1]
    }

    def "reports missing concrete entry-pointer witness"() {
        given:
        def path = path([deref("p.key")], [target()])
        def actual = new AddressMapper("p", "inspect", NODE)
            .processPath(path.document().operations())
        def malformed = copyMapping(actual, actual.memory(), [:], actual.values(),
            actual.nodeStates(), actual.inputAddresses())

        when:
        new GeneratedTestDataBuilder().build(path, malformed)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.UNRESOLVED_ENTRY_POINTER
    }

    def "malformed terminal operation index remains a typed invalid witness"() {
        given:
        def path = path([con("p != NULL"), deref("p.key")], [initial(), target()])
        def actual = new AddressMapper("p", "inspect", NODE)
            .processPath(path.document().operations())
        def malformed = new MappingResult(
            actual.memory(), actual.env(), actual.values(), actual.nodeStates(),
            actual.inputAddresses(), actual.constraints(), actual.targetFunction(),
            actual.rootVariable(), actual.structure(), ResultStatus.VIOLATION,
            ViolationKind.USE_AFTER_FREE, "malformed", 99)

        when:
        new GeneratedTestDataBuilder().build(path, malformed)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.BACKEND_RESULT_MISMATCH
        error.operationIndex() == 99
        error.provenance() == null
    }

    def "rejects a dangling backend pointer reference"() {
        given:
        def path = path([con("p != NULL"), deref("p.key")], [initial(), target()])
        def actual = new AddressMapper("p", "inspect", NODE)
            .processPath(path.document().operations())
        def malformed = copyMapping(actual, [1: [next: 99]], actual.env(), actual.values(),
            actual.nodeStates(), actual.inputAddresses())

        when:
        new GeneratedTestDataBuilder().build(path, malformed)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.UNRESOLVED_INPUT_ADDRESS
    }

    def "rejects an independent input object unreachable from root"() {
        given:
        def path = path([con("p != NULL"), deref("p.key")], [initial(), target()])
        def actual = new AddressMapper("p", "inspect", NODE)
            .processPath(path.document().operations())
        def malformed = copyMapping(actual, [1: [next: null], 2: [:]], actual.env(), actual.values(),
            [1: "allocated", 2: "allocated"], [1, 2] as Set)

        when:
        new GeneratedTestDataBuilder().build(path, malformed)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.UNREACHABLE_INPUT_OBJECT
    }

    def "validator rejects object reference to absent identity"() {
        given:
        def data = generate(path([con("p != NULL"), deref("p.key")],
            [initial(), target()])).testData()
        def object = data.objects().first()
        def malformedObject = new GeneratedTestData.HeapObject(
            object.id(), object.structureType(), object.scalarFields(),
            [next: new GeneratedTestData.ObjectReference("object_404", BACKEND_WITNESS)])
        def malformed = replaceObjects(data, [malformedObject])

        when:
        new GeneratedTestDataValidator().validateStructure(malformed)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.DANGLING_INPUT_REFERENCE
    }

    def "validator rejects incompatible object type"() {
        given:
        def data = generate(path([con("p != NULL"), deref("p.key")],
            [initial(), target()])).testData()
        def object = data.objects().first()
        def malformed = replaceObjects(data, [new GeneratedTestData.HeapObject(
            object.id(), "Other", object.scalarFields(), object.pointerFields())])

        when:
        new GeneratedTestDataValidator().validateStructure(malformed)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.STRUCTURE_MISMATCH
    }

    def "validator rejects scalar value that violates translated constraint"() {
        given:
        def path = twoNodePath()
        def success = generate(path)
        def data = success.testData()
        def second = data.objects()[1]
        def malformedSecond = new GeneratedTestData.HeapObject(
            second.id(), second.structureType(),
            [key: new GeneratedTestData.ScalarValue(0, BACKEND_WITNESS)],
            second.pointerFields())
        def malformed = replaceObjects(data, [data.objects()[0], malformedSecond])

        when:
        new GeneratedTestDataValidator().validate(malformed, path, success.mapping())

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.CONSTRAINT_VALIDATION_FAILED
    }

    def "validator rejects pointer value that violates translated relation"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.next == p"),
            deref("p.key")
        ], [initial(), initial(), target()])
        def success = generate(path)
        def data = success.testData()
        def first = data.objects()[0]
        def malformedFirst = new GeneratedTestData.HeapObject(
            first.id(), first.structureType(), first.scalarFields(),
            [next: new GeneratedTestData.NullPointer(BACKEND_WITNESS)])
        def malformed = replaceObjects(data, [malformedFirst])

        when:
        new GeneratedTestDataValidator().validate(malformed, path, success.mapping())

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.CONSTRAINT_VALIDATION_FAILED
    }

    def "validator rejects missing required scalar witness even when default differs"() {
        given:
        def path = path([
            con("p != NULL"),
            con("p.key == 42"),
            deref("p.key")
        ], [initial(), initial(), target()])
        def actual = new AddressMapper("p", "inspect", NODE)
            .processPath(path.document().operations())
        def incomplete = copyMapping(actual, actual.memory(), actual.env(), [:],
            actual.nodeStates(), actual.inputAddresses())
        def data = new GeneratedTestDataBuilder().build(path, incomplete)

        when:
        new GeneratedTestDataValidator().validate(data, path, incomplete)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.MISSING_REQUIRED_SCALAR_VALUE
    }

    def "generation is deterministic including object IDs and field order"() {
        given:
        def path = twoNodePath()

        expect:
        new GeneratedTestDataGenerator().generate(path).testData() ==
            new GeneratedTestDataGenerator().generate(path).testData()
    }

    def "MappingResult memory is deeply immutable"() {
        given:
        def fields = [next: null]
        def result = new MappingResult(
            [1: fields], [p: 1], [:], [1: "allocated"], [1] as Set,
            [], "inspect", "p", NODE, ResultStatus.SAFE, null, "", null)

        when:
        fields["next"] = 2

        then:
        result.memory()[1]["next"] == null

        when:
        result.memory()[1]["next"] = 2

        then:
        thrown(UnsupportedOperationException)
    }

    def "MappingResult rejects missing scalar witness values at construction"() {
        when:
        new MappingResult(
            [1: [:]], [p: 1], [(new heapmapper.model.FieldKey(1, "key")): null],
            [1: "allocated"], [1] as Set, [], "inspect", "p", NODE,
            ResultStatus.SAFE, null, "", null)

        then:
        thrown(NullPointerException)
    }

    private static TestDataGenerationResult.Success generate(ExtractedPath path) {
        def result = new GeneratedTestDataGenerator().generate(path)
        assert result instanceof TestDataGenerationResult.Success: result
        result as TestDataGenerationResult.Success
    }

    private static ExtractedPath twoNodePath() {
        path([
            con("p != NULL"),
            assign("second", "p.next"),
            con("second != NULL"),
            con("second.key == 42"),
            deref("second.key")
        ], [initial(), runtime(), runtime(), runtime(), target()])
    }

    private static ExtractedPath uafPath() {
        path([
            con("p != NULL"),
            assign("second", "p.next"),
            con("second != NULL"),
            con("second.key == 42"),
            new PathOperation.Free("second"),
            deref("second.key")
        ], [initial(), runtime(), runtime(), runtime(), runtime(), target()])
    }

    private static ExtractedPath path(
        List<PathOperation> operations,
        List<OperationPhase> phases,
        StructureModel structure = NODE
    ) {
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

    private static MappingResult copyMapping(
        MappingResult source,
        Map memory,
        Map env,
        Map values,
        Map states,
        Set inputs
    ) {
        new MappingResult(
            memory, env, values, states, inputs, source.constraints(),
            source.targetFunction(), source.rootVariable(), source.structure(),
            source.status(), source.violationKind(), source.diagnostic(),
            source.terminalOperationIndex())
    }

    private static GeneratedTestData replaceObjects(
        GeneratedTestData source,
        List<GeneratedTestData.HeapObject> objects
    ) {
        new GeneratedTestData(
            source.rootVariable(), source.targetFunction(), source.root(), source.structure(),
            objects, source.metadata())
    }

    private static GeneratedTestData.ObjectReference reference(
        GeneratedTestData.PointerValue value
    ) {
        assert value instanceof GeneratedTestData.ObjectReference
        value as GeneratedTestData.ObjectReference
    }

    private static OperationPhase initial() { OperationPhase.INITIAL_STATE_CONSTRAINT }
    private static OperationPhase runtime() { OperationPhase.RUNTIME_PATH_OPERATION }
    private static OperationPhase target() { OperationPhase.TARGET_OPERATION }
    private static PathOperation con(String value) { new PathOperation.Constraint(value) }
    private static PathOperation assign(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation deref(String value) { new PathOperation.Deref(value) }
}
