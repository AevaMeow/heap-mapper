package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.mapper.AddressMapper
import heapmapper.model.MappingResult
import heapmapper.model.MemoryObject
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.model.ViolationKind
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestDataException.Reason
import static heapmapper.generator.TestDataGenerationResult.FailureReason
import static heapmapper.generator.TestDataGenerationResult.Status

class PointerInitializationSpec extends Specification {

    private static final OperationPhase INITIAL = INITIAL_STATE_CONSTRAINT
    private static final OperationPhase RUNTIME = RUNTIME_PATH_OPERATION
    private static final OperationPhase TARGET = TARGET_OPERATION

    private static final StructureModel NODE = StructureModel.defaultNode()
    private static final PointerValue NULL = new PointerValue.NullPtr()
    private static final PointerValue UNKNOWN = new PointerValue.UnknownPtr()
    private static final PointerValue UNINITIALIZED = new PointerValue.UninitializedPtr()

    def "an unused local pointer declared #state keeps its state and does not change the generated input"() {
        given:
        def declared = path([
                con("p != NULL"), declare("q", state), deref("p.key")],
                [INITIAL, RUNTIME, TARGET])
        def baseline = path([con("p != NULL"), deref("p.key")], [INITIAL, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(declared)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().variables()["q"] == initial
        success.mapping().variables()["p"] == new PointerValue.KnownPtr(1)

        when:
        def reference = (TestDataGenerationResult.Success) new GeneratedTestDataGenerator().generate(baseline)

        then:
        success.mapping().inputStructure() == reference.mapping().inputStructure()
        success.mapping().objects() == reference.mapping().objects()
        success.testData().objects() == reference.testData().objects()
        success.testData().root() == reference.testData().root()
        new GeneratedTestDataValidator().validate(success.testData(), declared, success.mapping())
        noExceptionThrown()

        where:
        state           | initial
        "null"          | NULL
        "unknown"       | UNKNOWN
        "uninitialized" | UNINITIALIZED
    }

    def "a local pointer declared #state and then assigned #source ends as a known pointer"() {
        given:
        def path = path([
                con("p != NULL"), declare("x", state), assign("x", source), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().variables()["x"] == new PointerValue.KnownPtr(address)
        success.testData().objects().size() == objects
        reference(success.testData().root()).objectId() == "object_1"
        links(success.testData()) == expected

        when:
        new GeneratedTestDataValidator().validate(success.testData(), path, success.mapping())

        then:
        noExceptionThrown()

        where:
        state           | source   | address | objects | expected
        "uninitialized" | "p"      | 1       | 1       | ["object_1.next": "DEFAULT"]
        "unknown"       | "p"      | 1       | 1       | ["object_1.next": "DEFAULT"]
        "null"          | "p"      | 1       | 1       | ["object_1.next": "DEFAULT"]
        "uninitialized" | "p.next" | 2       | 2       | ["object_1.next": "object_2", "object_2.next": "DEFAULT"]
        "unknown"       | "p.next" | 2       | 2       | ["object_1.next": "object_2", "object_2.next": "DEFAULT"]
        "null"          | "p.next" | 2       | 2       | ["object_1.next": "object_2", "object_2.next": "DEFAULT"]
    }

    def "a NULL, object, NULL sequence leaves the local pointer NULL and keeps the object behind the root"() {
        given:
        def path = path([
                con("p != NULL"),
                declare("x", "null"),
                assign("x", "NULL"),
                assign("x", "p.next"),
                con("x != NULL"),
                assign("x", "NULL"),
                deref("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().status() == ResultStatus.SAFE
        success.mapping().variables()["x"] == NULL
        success.mapping().inputStructure()[1].pointerFields() == [next: new PointerValue.KnownPtr(2)]
        success.testData().objects().size() == 2
        success.testData().objects()[0].pointerFields()["next"] ==
                new GeneratedTestData.ObjectReference("object_2", BACKEND_WITNESS)

        when:
        new GeneratedTestDataValidator().validate(success.testData(), path, success.mapping())

        then:
        noExceptionThrown()
    }

    def "copying a known value keeps the alias, and reassigning one alias leaves the other one"() {
        given:
        def aliased = path([
                con("p != NULL"),
                declare("x", "uninitialized"),
                assign("x", "p"),
                declare("y", "unknown"),
                assign("y", "x"),
                deref("y.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])
        def reassigned = path([
                con("p != NULL"),
                declare("x", "uninitialized"),
                assign("x", "p"),
                declare("y", "unknown"),
                assign("y", "x"),
                assign("y", "x.next"),
                deref("y.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def alias = (TestDataGenerationResult.Success) new GeneratedTestDataGenerator().generate(aliased)
        def changed = (TestDataGenerationResult.Success) new GeneratedTestDataGenerator().generate(reassigned)

        then:
        alias.mapping().variables()["x"] == new PointerValue.KnownPtr(1)
        alias.mapping().variables()["y"] == new PointerValue.KnownPtr(1)
        alias.testData().objects().size() == 1

        and:
        changed.mapping().variables()["x"] == new PointerValue.KnownPtr(1)
        changed.mapping().variables()["y"] == new PointerValue.KnownPtr(2)
        changed.testData().objects().size() == 2

        when:
        new GeneratedTestDataValidator().validate(alias.testData(), aliased, alias.mapping())
        new GeneratedTestDataValidator().validate(changed.testData(), reassigned, changed.mapping())

        then:
        noExceptionThrown()
    }

    def "a local pointer declared #state and then dereferenced ends as #outcome"() {
        given:
        def path = path([con("p != NULL"), declare("q", state), deref("q.key")],
                [INITIAL, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == status
        outcome == "generated" ? result instanceof TestDataGenerationResult.Success
                : ((TestDataGenerationResult.Failure) result).reason() == FailureReason.valueOf(outcome)

        and: "the mapper never creates an input object for a NULL or an uninitialized pointer, and an unknown pointer is not an uninitialized one"
        def mapping = new AddressMapper("p", "inspect", NODE).processPath(path.document().operations())
        mapping.inputStructure().keySet() == inputs as Set
        mapping.status() == modelStatus
        mapping.violationKind() == modelKind

        where:
        state           | outcome                     | status                      | inputs  | modelStatus              | modelKind
        "null"          | "generated"                 | Status.SUCCESS              | [1]     | ResultStatus.VIOLATION  | ViolationKind.NULL_DEREFERENCE
        "unknown"       | "MISSING_POINTER_RELATION"  | Status.INCOMPLETE_INITIAL_STATE | [1, 2] | ResultStatus.SAFE   | null
        "uninitialized" | "generated"                 | Status.SUCCESS              | [1]     | ResultStatus.VIOLATION  | ViolationKind.UNINITIALIZED_POINTER_USE
    }

    def "the generator and a direct validation agree on a use of an uninitialized local pointer: a violation witness at the target"() {
        given:
        def uninitialized = path([con("p != NULL"), declare("q", "uninitialized"), deref("q.key")],
                [INITIAL, RUNTIME, TARGET])
        def mapping = new AddressMapper("p", "inspect", NODE).processPath(uninitialized.document().operations())

        when:
        def result = new GeneratedTestDataGenerator().generate(uninitialized)
        def data = new GeneratedTestDataBuilder().build(uninitialized, mapping)

        then:
        result instanceof TestDataGenerationResult.Success
        ((TestDataGenerationResult.Success) result).testData() == data
        data.metadata().replayStatus() == ResultStatus.VIOLATION
        data.metadata().replayViolationKind() == ViolationKind.UNINITIALIZED_POINTER_USE

        when:
        new GeneratedTestDataValidator().validate(data, uninitialized, mapping)

        then:
        noExceptionThrown()

        and: "a replay violation of another kind than the one the mapper recorded is rejected"
        def nullPath = path([con("p != NULL"), declare("q", "null"), deref("q.key")], [INITIAL, RUNTIME, TARGET])
        def nullMapping = new AddressMapper("p", "inspect", NODE).processPath(nullPath.document().operations())
        def mismatch = new MappingResult(nullMapping.objects(), nullMapping.inputStructure(),
                nullMapping.variables(), nullMapping.constraints(), "inspect", "p", NODE,
                ResultStatus.VIOLATION, ViolationKind.UNINITIALIZED_POINTER_USE, "", 2)
        def mislabelled = new GeneratedTestDataBuilder().build(nullPath, mismatch)
        def validator = new GeneratedTestDataValidator()

        when:
        validator.validate(mislabelled, nullPath, mismatch)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.BACKEND_RESULT_MISMATCH
        error.message.contains("concrete replay violation differs from backend result")
    }

    def "an uninitialized entry pointer is an unsupported pointer state in the builder"() {
        given:
        def path = path([deref("p.key")], [TARGET])
        def object = MemoryObject.heap(1, heapmapper.model.AllocationFamily.MALLOC, true)
        def mapping = new MappingResult([1: object], [1: object], [p: UNINITIALIZED], [],
                "inspect", "p", NODE, ResultStatus.SAFE, null, "", null)

        when:
        new GeneratedTestDataBuilder().build(path, mapping)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.UNSUPPORTED_POINTER_STATE
        error.message.contains("entry pointer p is uninitialized")
    }

    def "a local pointer declared unknown creates no object until it is assigned, while a read of a truly unknown pointer does"() {
        given:
        def declared = path([con("p != NULL"), declare("x", "unknown")], [INITIAL, RUNTIME])
        def assigned = path([con("p != NULL"), declare("x", "unknown"), assign("x", "p.next")],
                [INITIAL, RUNTIME, RUNTIME])
        def read = path([con("p != NULL"), declare("y", "unknown"), deref("y.key")],
                [INITIAL, RUNTIME, TARGET])

        expect:
        def declaredResult = mapper(declared)
        declaredResult.objects().keySet() == [1] as Set
        declaredResult.inputStructure().keySet() == [1] as Set
        declaredResult.variables()["x"] == UNKNOWN

        and: "the assignment, not the declaration, creates the object behind the local pointer"
        def assignedResult = mapper(assigned)
        assignedResult.objects().keySet() == [1, 2] as Set
        assignedResult.inputStructure()[1].pointerFields() == [next: new PointerValue.KnownPtr(2)]
        assignedResult.inputStructure()[2].pointerFields() == [:]
        assignedResult.variables()["x"] == new PointerValue.KnownPtr(2)

        and: "a read of a truly unknown pointer is materialized as an object of its own"
        def readResult = mapper(read)
        readResult.objects().keySet() == [1, 2] as Set
        readResult.inputStructure()[1].pointerFields() == [:]
        readResult.inputStructure()[2].pointerFields() == [:]
        readResult.variables()["y"] == new PointerValue.KnownPtr(2)
    }

    def "the declared state of a local pointer that is assigned at once does not change the generated input"() {
        given:
        def uninitialized = path([con("p != NULL"), declare("x", "uninitialized"), assign("x", "p.next"), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET])
        def unknown = path([con("p != NULL"), declare("x", "unknown"), assign("x", "p.next"), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET])
        def nullDeclared = path([con("p != NULL"), declare("x", "null"), assign("x", "p.next"), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET])

        when:
        def results = [uninitialized, unknown, nullDeclared].collect { new GeneratedTestDataGenerator().generate(it) }

        then:
        results*.status() == [Status.SUCCESS] * 3
        results.collect { ((TestDataGenerationResult.Success) it).testData().objects() }.unique().size() == 1
        results.collect { ((TestDataGenerationResult.Success) it).mapping().variables() }.unique().size() == 1
    }

    def "generation with declarations of all three states is repeatable"() {
        given:
        def path = path([
                con("p != NULL"),
                declare("unused", "uninitialized"),
                declare("other", "unknown"),
                declare("x", "null"),
                assign("x", "p.next"),
                deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def first = new GeneratedTestDataGenerator().generate(path)
        def second = new GeneratedTestDataGenerator().generate(path)

        then:
        first.status() == Status.SUCCESS
        second.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) first
        def repeated = (TestDataGenerationResult.Success) second
        success.testData() == repeated.testData()
        success.mapping().variables() == repeated.mapping().variables()
        success.mapping().inputStructure() == repeated.mapping().inputStructure()
        success.mapping().variables()["unused"] == UNINITIALIZED
        success.mapping().variables()["other"] == UNKNOWN
        success.mapping().variables()["x"] == new PointerValue.KnownPtr(2)
        success.testData().objects().size() == 2
    }

    private static MappingResult mapper(ExtractedPath path) {
        new AddressMapper("p", "inspect", NODE).processPath(path.document().operations())
    }

    private static GeneratedTestData.ObjectReference reference(GeneratedTestData.PointerValue value) {
        assert value instanceof GeneratedTestData.ObjectReference
        value as GeneratedTestData.ObjectReference
    }

    private static Map<String, String> links(GeneratedTestData data) {
        def result = [:]
        data.objects().each { object ->
            object.pointerFields().each { field, value ->
                result["${object.id()}.$field".toString()] = value instanceof GeneratedTestData.ObjectReference
                        ? value.objectId() : value.origin() == BACKEND_WITNESS ? "NULL" : "DEFAULT"
            }
        }
        result
    }

    private static ExtractedPath path(List<PathOperation> operations, List<OperationPhase> phases) {
        assert operations.size() == phases.size()
        def document = new PathDocument(NODE, "p", "inspect", operations)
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

    private static PathOperation con(String value) { new PathOperation.Constraint(value) }
    private static PathOperation assign(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation deref(String value) { new PathOperation.Deref(value) }
    private static PathOperation declare(String variable, String state) {
        new PathOperation.Declare(variable, state == "uninitialized" ? UNINITIALIZED
                : state == "unknown" ? UNKNOWN : NULL)
    }
}
