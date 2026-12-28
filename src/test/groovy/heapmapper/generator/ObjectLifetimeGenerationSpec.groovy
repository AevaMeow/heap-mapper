package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.mapper.AddressMapper
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT
import static heapmapper.generator.TestDataGenerationResult.FailureReason
import static heapmapper.generator.TestDataGenerationResult.Status

class ObjectLifetimeGenerationSpec extends Specification {

    private static final OperationPhase INITIAL = INITIAL_STATE_CONSTRAINT
    private static final OperationPhase RUNTIME = RUNTIME_PATH_OPERATION
    private static final OperationPhase TARGET = TARGET_OPERATION
    private static final StructureModel NODE = StructureModel.defaultNode()

    def "a local object of #origin storage is refused as unsupported semantics before any input is built"() {
        given:
        def path = path([
                con("p != NULL"), enter(), addrOf("local", origin), assign("x", "local"), leave(), deref("p.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result instanceof TestDataGenerationResult.Failure
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.UNSUPPORTED_SEMANTICS
        failure.reason() == FailureReason.LOCAL_OBJECT_UNSUPPORTED
        failure.reasonCode() == "LOCAL_OBJECT_UNSUPPORTED"
        failure.operationIndex() == 2
        failure.diagnostic() == ("local object local of " + origin
                + " storage cannot be projected to the initial heap")

        where:
        origin << [MemoryOrigin.AUTOMATIC, MemoryOrigin.STATIC, MemoryOrigin.UNKNOWN]
    }

    def "a scope exit without a matching entry is reported as unsupported backend semantics"() {
        given:
        def path = path([con("p != NULL"), leave(), deref("p.key")], [INITIAL, RUNTIME, TARGET])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        def failure = (TestDataGenerationResult.Failure) result
        failure.status() == Status.UNSUPPORTED_SEMANTICS
        failure.reason() == FailureReason.BACKEND_UNSUPPORTED
        failure.diagnostic() == "scope exit without a matching scope entry"
    }

    def "scope operations without local objects do not change the generated input"() {
        given:
        def plain = path([con("p != NULL"), assign("x", "p.next"), con("x.key == 5"), deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, TARGET])
        def scoped = path([
                con("p != NULL"), enter(), enter(), assign("x", "p.next"), con("x.key == 5"), leave(),
                deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

        when:
        def first = new GeneratedTestDataGenerator().generate(plain)
        def second = new GeneratedTestDataGenerator().generate(scoped)

        then:
        first.status() == Status.SUCCESS
        second.status() == Status.SUCCESS
        def expected = (TestDataGenerationResult.Success) first
        def actual = (TestDataGenerationResult.Success) second
        actual.testData().objects() == expected.testData().objects()
        actual.testData().root() == expected.testData().root()
        actual.testData().metadata().witnessPseudoAddresses()
                == expected.testData().metadata().witnessPseudoAddresses()
        actual.mapping().objects() == expected.mapping().objects()
        actual.mapping().inputStructure() == expected.mapping().inputStructure()
        actual.mapping().variables() == expected.mapping().variables()
        actual.mapping().constraints() == expected.mapping().constraints()
        actual.mapping().status() == ResultStatus.SAFE
        actual.testData().objects().size() == 2
    }

    def "generation for a path with scopes is repeatable"() {
        given:
        def path = path([
                con("p != NULL"), enter(), assign("x", "p.next"), enter(), con("x.key == 5"),
                deref("x.key")],
                [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET])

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
    }

    def "the validator follows nested scopes and rejects an exit without an entry"() {
        given:
        def balanced = path([enter(), enter(), deref("p.key"), leave()], [RUNTIME, RUNTIME, TARGET, RUNTIME])
        def unbalanced = path([leave(), deref("p.key")], [RUNTIME, TARGET])
        def mapping = new AddressMapper("p", "inspect", NODE).processPath([deref("p.key")], [TARGET])

        when:
        new GeneratedTestDataValidator().validate(data(balanced), balanced, mapping)

        then:
        noExceptionThrown()

        when:
        new GeneratedTestDataValidator().validate(data(unbalanced), unbalanced, mapping)

        then:
        def error = thrown(GeneratedTestDataException)
        error.reason() == GeneratedTestDataException.Reason.BACKEND_RESULT_MISMATCH
        error.operationIndex() == 0
        error.message.contains("scope exit without a matching scope entry")
    }

    private static GeneratedTestData data(ExtractedPath path) {
        def object = new GeneratedTestData.HeapObject("object_1", "Node",
                [key: new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)],
                [next: new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)])
        new GeneratedTestData("p", "inspect",
                new GeneratedTestData.ObjectReference("object_1", BACKEND_WITNESS), NODE, [object],
                new GeneratedTestData.GenerationMetadata(
                        ResultStatus.SAFE, null, null, [object_1: 1], path.provenance()))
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
    private static PathOperation addrOf(String variable, MemoryOrigin origin) {
        new PathOperation.AddrOf(variable, origin)
    }
}
