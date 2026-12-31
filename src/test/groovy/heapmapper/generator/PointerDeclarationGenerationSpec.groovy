package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.model.ViolationKind
import spock.lang.Specification

import static heapmapper.generator.TestDataGenerationResult.FailureReason
import static heapmapper.generator.TestDataGenerationResult.Status

class PointerDeclarationGenerationSpec extends Specification {

    private static final StructureModel NODE = StructureModel.defaultNode()

    def "a declaration followed by an assignment is replayed and generates an input"() {
        given:
        def path = path([
                con("p != NULL"),
                new PathOperation.Declare("x", new PointerValue.NullPtr()),
                asgn("x", "p"),
                der("x.key")], [initial(), runtime(), runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def data = (result as TestDataGenerationResult.Success).testData()
        data.objects()*.id() == ["object_1"]
        data.objects().first().scalarFields()["key"].value() == 0
    }

    def "a pointer that stays NULL after its declaration is not part of the generated input"() {
        given:
        def path = path([
                con("p != NULL"),
                new PathOperation.Declare("x", new PointerValue.NullPtr()),
                der("p.key")], [initial(), runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().env() == [p: 1, x: null]
        success.testData().objects().size() == 1
    }

    def "an unused uninitialized declaration does not prevent generation"() {
        given:
        def declared = path([
                con("p != NULL"),
                new PathOperation.Declare("q", new PointerValue.UninitializedPtr()),
                der("p.key")], [initial(), runtime(), target()])
        def withoutDeclaration = path([con("p != NULL"), der("p.key")], [initial(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(declared)

        then:
        result.status() == Status.SUCCESS
        def success = (TestDataGenerationResult.Success) result
        success.mapping().variables()["q"] instanceof PointerValue.UninitializedPtr
        success.mapping().inputStructure().keySet() == [1] as Set
        success.testData().objects()*.id() == ["object_1"]
        def baseline = (TestDataGenerationResult.Success) new GeneratedTestDataGenerator().generate(withoutDeclaration)
        success.testData().objects() == baseline.testData().objects()
        success.testData().root() == baseline.testData().root()
        success.testData().metadata().witnessPseudoAddresses() == baseline.testData().metadata().witnessPseudoAddresses()
        success.mapping().inputStructure() == baseline.mapping().inputStructure()
        success.mapping().variables()["p"] == baseline.mapping().variables()["p"]

        when:
        new GeneratedTestDataValidator().validate(success.testData(), declared, success.mapping())

        then:
        noExceptionThrown()
    }

    def "a use of an uninitialized pointer at the target is a violation witness of the model, not an unsupported state"() {
        given:
        def path = path([
                con("p != NULL"),
                new PathOperation.Declare("q", new PointerValue.UninitializedPtr()),
                der("q.key")], [initial(), runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result instanceof TestDataGenerationResult.Success
        def success = (TestDataGenerationResult.Success) result
        success.mapping().status() == ResultStatus.VIOLATION
        success.mapping().violationKind() == ViolationKind.UNINITIALIZED_POINTER_USE
        success.mapping().terminalOperationIndex() == 2
        success.mapping().variables()["q"] == new PointerValue.UninitializedPtr()
        success.testData().metadata().replayStatus() == ResultStatus.VIOLATION
        success.testData().metadata().replayViolationKind() == ViolationKind.UNINITIALIZED_POINTER_USE
        success.testData().metadata().terminalOperationIndex() == 2
        success.testData().objects()*.id() == ["object_1"]
        success.testData().root() instanceof GeneratedTestData.ObjectReference

        and: "the uninitialized pointer itself never becomes an input object"
        success.mapping().inputStructure().keySet() == [1] as Set
        success.testData().metadata().witnessPseudoAddresses() == [object_1: 1]

        and: "the independent validation reproduces the same violation at the same operation"
        new GeneratedTestDataValidator().validate(success.testData(), path, success.mapping())
    }

    def "a path without the entry pointer is a missing witness even if it also uses an uninitialized pointer"() {
        given:
        def path = path([
                new PathOperation.Declare("q", new PointerValue.UninitializedPtr()),
                der("q.key")], [runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.MISSING_WITNESS
        ((TestDataGenerationResult.Failure) result).reason() == FailureReason.UNRESOLVED_ENTRY_POINTER
    }

    def "an invalid declaration is reported as unsupported backend semantics"() {
        given:
        def path = path([
                con("p != NULL"),
                new PathOperation.Declare("p", new PointerValue.UnknownPtr()),
                der("p.key")], [initial(), runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.UNSUPPORTED_SEMANTICS
        def failure = (TestDataGenerationResult.Failure) result
        failure.reason() == FailureReason.BACKEND_UNSUPPORTED
        failure.diagnostic().contains("used before its declaration")
    }

    def "a result with an unknown declared pointer is representable for the generator"() {
        given:
        def path = path([
                new PathOperation.Declare("u", new PointerValue.UnknownPtr()),
                con("p != NULL"),
                der("p.key")], [runtime(), runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.SUCCESS
        ((TestDataGenerationResult.Success) result).mapping().variables()["u"] instanceof PointerValue.UnknownPtr
    }

    def "repeated assignments keep the last value and restore the initial structure"() {
        given:
        def path = path([
                con("p != NULL"),
                new PathOperation.Declare("x", new PointerValue.NullPtr()),
                asgn("x", "p"),
                asgn("x", "p.next"),
                der("x.key")], [initial(), runtime(), runtime(), runtime(), target()])

        when:
        TestDataGenerationResult.Success success = new GeneratedTestDataGenerator().generate(path)

        then:
        success.status() == Status.SUCCESS
        success.mapping().env() == [p: 1, x: 2]
        success.mapping().variables()["x"] == new PointerValue.KnownPtr(2)
        success.testData().objects()*.id() == ["object_1", "object_2"]
        matchesEntryStructure(success)
    }

    def "copying a defined value keeps one object behind #count variables"() {
        given:
        def names = ["x", "y", "z"].take(count)
        def operations = [con("p != NULL")]
        def phases = [initial()]
        names.eachWithIndex { name, index ->
            operations << new PathOperation.Declare(name, new PointerValue.NullPtr())
            operations << asgn(name, index == 0 ? "p" : names[index - 1])
            phases << runtime()
            phases << runtime()
        }
        operations << der(names.last() + ".key")
        phases << target()

        when:
        TestDataGenerationResult.Success success =
                new GeneratedTestDataGenerator().generate(path(operations, phases))

        then:
        success.status() == Status.SUCCESS
        success.mapping().env().values().toSet() == [1] as Set
        success.mapping().env().keySet() == (["p"] + names) as Set
        success.testData().objects()*.id() == ["object_1"]
        matchesEntryStructure(success)

        where:
        count << [1, 2, 3]
    }

    def "the same input is generated and validated on repeated runs"() {
        given:
        def path = path([
                con("p != NULL"),
                new PathOperation.Declare("x", new PointerValue.NullPtr()),
                asgn("x", "p"),
                asgn("x", "p.next"),
                con("x.key == 42"),
                der("x.key")], [initial(), runtime(), runtime(), runtime(), runtime(), target()])
        def generator = new GeneratedTestDataGenerator()
        def validator = new GeneratedTestDataValidator()

        when:
        def first = generator.generate(path)
        def second = generator.generate(path)

        then:
        first instanceof TestDataGenerationResult.Success
        second instanceof TestDataGenerationResult.Success
        first.testData() == second.testData()

        when:
        validator.validate(first.testData(), path, first.mapping())
        validator.validate(second.testData(), path, second.mapping())

        then:
        noExceptionThrown()
        matchesEntryStructure((TestDataGenerationResult.Success) first)
    }

    private static boolean matchesEntryStructure(TestDataGenerationResult.Success success) {
        def witness = success.testData().metadata().witnessPseudoAddresses()
        def structure = success.mapping().inputStructure()
        return witness.values().toSet() == structure.keySet()
                && success.testData().objects().every { object ->
                    def entry = structure[witness[object.id()]]
                    object.pointerFields().every { field, value ->
                        value instanceof GeneratedTestData.ObjectReference
                                ? entry.pointerFields()[field] == new PointerValue.KnownPtr(witness[value.objectId()])
                                : value.origin() == GeneratedTestData.ValueOrigin.BACKEND_WITNESS
                                    ? entry.pointerFields()[field] == new PointerValue.NullPtr()
                                    : !entry.pointerFields().containsKey(field)
                    } && object.scalarFields().every { field, value ->
                        value.origin() != GeneratedTestData.ValueOrigin.BACKEND_WITNESS
                                ? !entry.scalarFields().containsKey(field)
                                : entry.scalarFields()[field] == value.value()
                    }
                }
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

    private static OperationPhase initial() { OperationPhase.INITIAL_STATE_CONSTRAINT }
    private static OperationPhase runtime() { OperationPhase.RUNTIME_PATH_OPERATION }
    private static OperationPhase target() { OperationPhase.TARGET_OPERATION }
    private static PathOperation con(String value) { new PathOperation.Constraint(value) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation der(String value) { new PathOperation.Deref(value) }
}
