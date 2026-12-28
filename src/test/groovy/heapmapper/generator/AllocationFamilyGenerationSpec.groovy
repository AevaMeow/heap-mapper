package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.model.AllocationFamily
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.model.ViolationKind
import spock.lang.Specification

import static heapmapper.generator.GeneratedTestDataException.Reason

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.generator.TestDataGenerationResult.FailureReason
import static heapmapper.generator.TestDataGenerationResult.Status

class AllocationFamilyGenerationSpec extends Specification {

    private static final OperationPhase INITIAL = INITIAL_STATE_CONSTRAINT
    private static final OperationPhase RUNTIME = RUNTIME_PATH_OPERATION
    private static final OperationPhase TARGET = TARGET_OPERATION
    private static final StructureModel NODE = StructureModel.defaultNode()

    def "with the NEW_SCALAR input policy a delete of the input object at the target is generated and replayed"() {
        given:
        def path = path([con("p != NULL"), new PathOperation.Delete("p")], [INITIAL, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path, AllocationFamily.NEW_SCALAR)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().status() == ResultStatus.SAFE
        success.mapping().object(1).allocationFamily() == AllocationFamily.NEW_SCALAR
        success.mapping().object(1).lifetime() == LifetimeState.EXPIRED
        success.mapping().object(1).endReason() == LifetimeEndReason.DEALLOCATED
        success.mapping().inputStructure().get(1).allocationFamily() == AllocationFamily.NEW_SCALAR
        success.mapping().inputStructure().get(1).lifetime() == LifetimeState.LIVE
        success.testData().objects()*.id() == ["object_1"]
        success.testData().metadata().replayStatus() == ResultStatus.SAFE
        success.testData().metadata().witnessPseudoAddresses() == [object_1: 1]
    }

    def "with the MALLOC input policy the same delete is refused as a mismatch of the family, not as UNSAT"() {
        given:
        def path = path([con("p != NULL"), new PathOperation.Delete("p")], [INITIAL, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path, AllocationFamily.MALLOC)

        then:
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.UNSUPPORTED_SEMANTICS
        failure.reason() == FailureReason.BACKEND_UNSUPPORTED
        failure.diagnostic() == "delete does not apply to the MALLOC object 1 referenced by p"
    }

    def "a runtime allocation by #operation is refused by the generator before the mapper runs"() {
        given:
        def path = path([creation, deref("x.key")], [RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.UNSUPPORTED_SEMANTICS
        failure.reason() == FailureReason.RUNTIME_ALLOCATION_UNSUPPORTED
        failure.operationIndex() == 0

        where:
        operation | creation
        "malloc"  | new PathOperation.Malloc("x")
        "calloc"  | new PathOperation.Calloc("x")
        "new"     | new PathOperation.New("x")
        "new[]"   | new PathOperation.NewArray("x")
    }

    def "a double delete at the target is reproduced by the validator"() {
        given:
        def path = path([con("p != NULL"), new PathOperation.Delete("p"), new PathOperation.Delete("p")],
                [INITIAL, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path, AllocationFamily.NEW_SCALAR)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().status() == ResultStatus.VIOLATION
        success.mapping().violationKind() == ViolationKind.DOUBLE_FREE
        success.mapping().terminalOperationIndex() == 2
        success.mapping().diagnostic() == "double delete of pointer p"
        success.testData().metadata().replayViolationKind() == ViolationKind.DOUBLE_FREE
        success.testData().metadata().terminalOperationIndex() == 2
    }

    def "a wrong deallocation after the lifetime ended is refused before generation"() {
        given:
        def path = path([con("p != NULL"), new PathOperation.Delete("p"), new PathOperation.Free("p")],
                [INITIAL, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path, AllocationFamily.NEW_SCALAR)

        then:
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.UNSUPPORTED_SEMANTICS
        failure.reason() == FailureReason.BACKEND_UNSUPPORTED
        failure.diagnostic() == "free does not apply to the NEW_SCALAR object 1 referenced by p"
    }

    def "the validator refuses a deallocation that does not match the family of the input object"() {
        given:
        def deleted = new GeneratedTestDataGenerator().generate(
                path([con("p != NULL"), new PathOperation.Delete("p")], [INITIAL, TARGET], "deallocation"),
                AllocationFamily.NEW_SCALAR)
        def freed = path([con("p != NULL"), new PathOperation.Free("p")], [INITIAL, TARGET], "deallocation")

        when:
        new GeneratedTestDataValidator().validate(((TestDataGenerationResult.Success) deleted).testData(), freed,
                ((TestDataGenerationResult.Success) deleted).mapping())

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == Reason.BACKEND_RESULT_MISMATCH
        error.message.contains("free of the input object object_1 of the NEW_SCALAR family does not match")
    }

    def "the free target of the C policy keeps its earlier result"() {
        given:
        def path = path([con("p != NULL"), new PathOperation.Free("p")], [INITIAL, TARGET])

        when:
        def legacy = new GeneratedTestDataGenerator().generate(path)
        def explicit = new GeneratedTestDataGenerator().generate(path, AllocationFamily.MALLOC)

        then:
        legacy.status() == Status.SUCCESS
        explicit.status() == Status.SUCCESS
        def a = (TestDataGenerationResult.Success) legacy
        def b = (TestDataGenerationResult.Success) explicit
        a.testData() == b.testData()
        a.mapping().objects() == b.mapping().objects()
        a.mapping().inputStructure() == b.mapping().inputStructure()
        a.mapping().object(1).allocationFamily() == AllocationFamily.MALLOC
        a.mapping().object(1).endReason() == LifetimeEndReason.DEALLOCATED
    }

    def "an input family that the harness cannot materialize is refused"() {
        given:
        def path = path([con("p != NULL"), deref("p.key")], [INITIAL, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path, AllocationFamily.NEW_ARRAY)

        then:
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.UNSUPPORTED_SEMANTICS
        failure.reason() == FailureReason.BACKEND_UNSUPPORTED
        failure.diagnostic().contains("MALLOC or NEW_SCALAR")
    }

    def "generation with the NEW_SCALAR policy is repeatable"() {
        given:
        def path = path([con("p != NULL"), asgn("x", "p.next"), new PathOperation.Delete("x")],
                [INITIAL, RUNTIME, TARGET])

        when:
        def first = new GeneratedTestDataGenerator().generate(path, AllocationFamily.NEW_SCALAR)
        def second = new GeneratedTestDataGenerator().generate(path, AllocationFamily.NEW_SCALAR)

        then:
        first.status() == Status.SUCCESS
        second.status() == Status.SUCCESS
        def a = (TestDataGenerationResult.Success) first
        def b = (TestDataGenerationResult.Success) second
        a.testData() == b.testData()
        a.mapping().objects() == b.mapping().objects()
        a.mapping().inputStructure() == b.mapping().inputStructure()
        a.mapping().object(1).allocationFamily() == AllocationFamily.NEW_SCALAR
        a.mapping().object(2).allocationFamily() == AllocationFamily.NEW_SCALAR
        a.mapping().object(2).endReason() == LifetimeEndReason.DEALLOCATED
        a.mapping().inputStructure().get(2).lifetime() == LifetimeState.LIVE
    }

    private static ExtractedPath path(List<PathOperation> operations, List<OperationPhase> phases,
                                      String code = null) {
        assert operations.size() == phases.size()
        def document = new PathDocument(NODE, "p", "inspect", operations)
        def provenance = phases.withIndex().collect { phase, index ->
            new OperationProvenance(
                    index as int,
                    phase,
                    new SourceLocation("fixture.c", index + 1, 1),
                    "inspect",
                    ["node:${index}".toString()],
                    code ?: operations[index].toString(),
                    "test operation ${index}".toString())
        }
        new ExtractedPath(document, provenance)
    }

    private static PathOperation con(String value) { new PathOperation.Constraint(value) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation deref(String value) { new PathOperation.Deref(value) }
}
