package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.generator.GeneratedTestDataException.Reason
import heapmapper.mapper.AddressMapper
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MappingResult
import heapmapper.model.MemoryObject
import heapmapper.model.MemoryOrigin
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
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT
import static heapmapper.generator.TestDataGenerationResult.FailureReason
import static heapmapper.generator.TestDataGenerationResult.Status

class LocalObjectGenerationSpec extends Specification {

    private static final OperationPhase INITIAL = INITIAL_STATE_CONSTRAINT
    private static final OperationPhase RUNTIME = RUNTIME_PATH_OPERATION
    private static final OperationPhase TARGET = TARGET_OPERATION
    private static final StructureModel NODE = StructureModel.defaultNode()
    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)
    private static final def AT_3 = new PointerValue.KnownPtr(3)

    def "a local automatic object is created by the path and is not part of the generated input"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("local"), assign("local.key", "42"), assign("local.next", "p"),
                assign("current", "local"), assign("next", "current.next"), deref("next.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        def mapping = success.mapping()
        mapping.status() == ResultStatus.SAFE
        mapping.objects().keySet() == [1, 2] as Set
        mapping.object(1).input()
        mapping.object(2).origin() == MemoryOrigin.AUTOMATIC
        mapping.object(2).lifetime() == LifetimeState.LIVE
        !mapping.object(2).input()
        mapping.object(2).scalarFields() == [key: 42]
        mapping.object(2).pointerFields() == [next: AT_1]
        mapping.inputStructure().keySet() == [1] as Set
        mapping.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        mapping.variables() == [p: AT_1, local: AT_2, current: AT_2, next: AT_1]

        and:
        def data = success.testData()
        data.objects()*.id() == ["object_1"]
        data.root() == new GeneratedTestData.ObjectReference("object_1", BACKEND_WITNESS)
        data.objects()[0].scalarFields() == [key: new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)]
        data.objects()[0].pointerFields() == [next: new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)]
        data.metadata().witnessPseudoAddresses() == [object_1: 1]
        data.metadata().replayStatus() == ResultStatus.SAFE
    }

    def "a local object of a nested block ends its lifetime and leaves the environment before the target"() {
        given:
        def path = path([
                con("p != NULL"), declare("second"), enter(), addrOf("local"), assign("local.next", "p"),
                assign("second", "local.next"), leave(), deref("second.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        def mapping = success.mapping()
        mapping.object(2).origin() == MemoryOrigin.AUTOMATIC
        mapping.object(2).lifetime() == LifetimeState.EXPIRED
        mapping.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        mapping.object(2).pointerFields() == [next: AT_1]
        mapping.variables() == [p: AT_1, second: AT_1]
        mapping.inputStructure().keySet() == [1] as Set
        success.testData().objects()*.id() == ["object_1"]
    }

    def "two pointers to one local object keep one identity and one field state"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("local"), assign("first", "local"), assign("second", "local"),
                assign("first.key", "7"), deref("second.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def mapping = ((TestDataGenerationResult.Success) result).mapping()
        mapping.objects().keySet() == [1, 2] as Set
        mapping.variables() == [p: AT_1, local: AT_2, first: AT_2, second: AT_2]
        mapping.object(2).scalarFields() == [key: 7]
    }

    def "two local objects are independent instances"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("a"), addrOf("b"), assign("a.key", "1"), assign("b.key", "2"),
                assign("first", "a"), assign("second", "b"), deref("first.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def mapping = ((TestDataGenerationResult.Success) result).mapping()
        mapping.objects().keySet() == [1, 2, 3] as Set
        mapping.object(2) != mapping.object(3)
        mapping.object(2).scalarFields() == [key: 1]
        mapping.object(3).scalarFields() == [key: 2]
        mapping.variables() == [p: AT_1, a: AT_2, b: AT_3, first: AT_2, second: AT_3]
    }

    def "a reference to a local object is reassigned within the lifetime of the object"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("local"), declare("current"), assign("current", "local"),
                assign("current", "p"), assign("current", "local"), deref("current.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def mapping = ((TestDataGenerationResult.Success) result).mapping()
        mapping.variables() == [p: AT_1, local: AT_2, current: AT_2]
        success(result).testData().objects()*.id() == ["object_1"]
    }

    def "fields of a local object are changed on the path and checked through a pointer"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("local"), assign("local.key", "1"), assign("local.key", "2"),
                assign("current", "local"), con("current.key == 2"), deref("current.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def mapping = ((TestDataGenerationResult.Success) result).mapping()
        mapping.object(2).scalarFields() == [key: 2]
        mapping.variables() == [p: AT_1, local: AT_2, current: AT_2]
    }

    def "runtime stores into input objects do not change the generated entry structure"() {
        given:
        def path = path([
                con("p != NULL"), con("p.next == p"), addrOf("local"), assign("p.next", "local"),
                assign("y", "p.next"), deref("y.key")],
                [INITIAL, INITIAL, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        def mapping = success.mapping()
        mapping.object(1).pointerFields() == [next: AT_2]
        mapping.inputStructure().get(1).pointerFields() == [next: AT_1]
        mapping.object(2).origin() == MemoryOrigin.AUTOMATIC
        mapping.variables() == [p: AT_1, local: AT_2, y: AT_2]
        success.testData().objects()*.id() == ["object_1"]
        success.testData().objects()[0].pointerFields()["next"] == new GeneratedTestData.ObjectReference("object_1", BACKEND_WITNESS)
    }

    def "a use of a local object after its scope at the target is generated as a violation of its own kind"() {
        given:
        def path = path([
                con("p != NULL"), enter(), addrOf("local"), assign("saved", "local"), leave(), deref("saved.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().status() == ResultStatus.VIOLATION
        success.mapping().violationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        success.mapping().terminalOperationIndex() == 5
        success.testData().metadata().replayStatus() == ResultStatus.VIOLATION
        success.testData().metadata().replayViolationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        success.testData().objects()*.id() == ["object_1"]
    }

    def "a read of an uninitialized pointer field of a local object is a violation of the mapper wherever it happens, and is not a supported target operation"() {
        given:
        def path = path([con("p != NULL"), addrOf("local"), use],
                [INITIAL, RUNTIME, TARGET])

        when:
        def mapping = new AddressMapper("p", "inspect", NODE).processPath(path.document().operations())
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        mapping.status() == ResultStatus.VIOLATION
        mapping.violationKind() == ViolationKind.UNINITIALIZED_POINTER_USE
        mapping.terminalOperationIndex() == 2
        mapping.object(2).pointerFields() == [next: new PointerValue.UninitializedPtr()]
        mapping.object(2).origin() == MemoryOrigin.AUTOMATIC
        mapping.inputStructure().keySet() == [1] as Set

        and: "the supported target operations are dereferences and deallocations only"
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.UNSUPPORTED_SEMANTICS
        failure.reason() == FailureReason.UNSUPPORTED_OPERATION_PHASE
        failure.diagnostic().contains("target operation must be a dereference or a deallocation")

        where:
        use                    | _
        assign("x", "local.next") | null
    }

    def "a read of an uninitialized pointer field of a local object before the target is not generated"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("local"), assign("x", "local.next"), deref("p.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.INCOMPLETE_INITIAL_STATE
        failure.reason() == FailureReason.INCOMPLETE_INITIAL_STATE
    }

    def "an automatic local object of a block that ends before the target is generated"() {
        given:
        def path = path([
                con("p != NULL"), enter(), addrOf("local"), assign("x", "local"), leave(), deref("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().object(2).lifetime() == LifetimeState.EXPIRED
        success.mapping().object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        success.mapping().variables() == [p: AT_1, x: AT_2]
        success.testData().objects()*.id() == ["object_1"]
    }

    def "two local objects of one type with different fields are identified by creation order"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("a"), assign("a.key", "1"), addrOf("b"), assign("b.key", "2"),
                assign("x", "a"), assign("y", "b"), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def mapping = ((TestDataGenerationResult.Success) result).mapping()
        mapping.object(2).scalarFields() == [key: 1]
        mapping.object(3).scalarFields() == [key: 2]
        mapping.variables() == [p: AT_1, a: AT_2, b: AT_3, x: AT_2, y: AT_3]
    }

    def "local objects of #kind blocks are identified in creation order also when a name is reused"() {
        given:
        def path = path(operations, phases)

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def mapping = ((TestDataGenerationResult.Success) result).mapping()
        mapping.object(2).scalarFields() == [key: 1]
        mapping.object(3).scalarFields() == [key: 2]
        mapping.object(2).lifetime() == LifetimeState.EXPIRED
        mapping.object(3).lifetime() == LifetimeState.EXPIRED
        mapping.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        mapping.object(3).endReason() == LifetimeEndReason.SCOPE_EXIT
        mapping.variables() == [p: AT_1, first: AT_2, second: AT_3]
        success(result).testData().objects()*.id() == ["object_1"]

        where:
        kind       | operations | phases
        "nested"   | [con("p != NULL"), enter(), addrOf("outer"), assign("outer.key", "1"), assign("first", "outer"),
                       enter(), addrOf("inner"), assign("inner.key", "2"), assign("second", "inner"), leave(), leave(),
                       deref("p.key")] |
                      [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET]
        "sequential" | [con("p != NULL"), enter(), addrOf("tmp"), assign("tmp.key", "1"), assign("first", "tmp"), leave(),
                         enter(), addrOf("tmp"), assign("tmp.key", "2"), assign("second", "tmp"), leave(), deref("p.key")] |
                        [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET]
    }

    def "the validator rejects permuted identifiers of local objects: #description"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("a"), assign("a.key", "1"), addrOf("b"), assign("b.key", "2"),
                assign("x", "a"), assign("y", "b"), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])
        def success = (TestDataGenerationResult.Success) new GeneratedTestDataGenerator().generate(path)
        def mapping = success.mapping()
        def variables = new LinkedHashMap<>(mapping.variables())
        def first = variables[swapped[0]]
        variables[swapped[0]] = variables[swapped[1]]
        variables[swapped[1]] = first
        def permuted = new MappingResult(mapping.objects(), mapping.inputStructure(), variables,
                mapping.constraints(), mapping.targetFunction(), mapping.rootVariable(), mapping.structure(),
                mapping.status(), mapping.violationKind(), mapping.diagnostic(), mapping.terminalOperationIndex())

        when:
        new GeneratedTestDataValidator().validate(success.testData(), path, permuted)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.INCONSISTENT_OBJECT_IDENTITY
        error.message.contains("differs from backend for " + swapped[0])

        where:
        description              | swapped
        "the object names"       | ["a", "b"]
        "the pointer names"      | ["x", "y"]
        "an object and a pointer" | ["a", "y"]
    }

    def "the validator does not depend on the order of the object and variable maps"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("a"), assign("a.key", "1"), addrOf("b"), assign("b.key", "2"),
                assign("x", "a"), assign("y", "b"), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])
        def success = (TestDataGenerationResult.Success) new GeneratedTestDataGenerator().generate(path)
        def mapping = success.mapping()
        def reversedObjects = new LinkedHashMap<Integer, MemoryObject>()
        mapping.objects().keySet().toList().reverse().each { address ->
            reversedObjects.put(address, mapping.object(address))
        }
        def reversedVariables = new LinkedHashMap<String, PointerValue>()
        mapping.variables().keySet().toList().reverse().each { name ->
            reversedVariables.put(name, mapping.variables()[name])
        }
        def reversedEntry = new LinkedHashMap<Integer, MemoryObject>()
        mapping.inputStructure().keySet().toList().reverse().each { address ->
            reversedEntry.put(address, mapping.inputStructure()[address])
        }
        def reordered = new MappingResult(reversedObjects, reversedEntry, reversedVariables,
                mapping.constraints(), mapping.targetFunction(), mapping.rootVariable(), mapping.structure(),
                mapping.status(), mapping.violationKind(), mapping.diagnostic(), mapping.terminalOperationIndex())

        when:
        new GeneratedTestDataValidator().validate(success.testData(), path, reordered)

        then:
        noExceptionThrown()
        reversedObjects.keySet().toList() == [3, 2, 1]
    }

    def "generation for a path with a local object is repeatable"() {
        given:
        def path = path([
                con("p != NULL"), addrOf("local"), assign("local.key", "42"), assign("local.next", "p"),
                assign("current", "local"), assign("next", "current.next"), deref("next.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def first = new GeneratedTestDataGenerator().generate(path)
        def second = new GeneratedTestDataGenerator().generate(path)

        then:
        first.status() == Status.SUCCESS
        second.status() == Status.SUCCESS
        def a = (TestDataGenerationResult.Success) first
        def b = (TestDataGenerationResult.Success) second
        a.testData() == b.testData()
        a.mapping().objects() == b.mapping().objects()
        a.mapping().inputStructure() == b.mapping().inputStructure()
        a.mapping().variables() == b.mapping().variables()
    }

    private static TestDataGenerationResult.Success success(TestDataGenerationResult result) {
        (TestDataGenerationResult.Success) result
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
    private static PathOperation enter() { new PathOperation.EnterScope() }
    private static PathOperation leave() { new PathOperation.LeaveScope() }
    private static PathOperation addrOf(String variable) {
        new PathOperation.AddrOf(variable, MemoryOrigin.AUTOMATIC)
    }
    private static PathOperation declare(String variable) {
        new PathOperation.Declare(variable, new PointerValue.NullPtr())
    }
}
