package heapmapper.generator

import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.StructureModel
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

    def "a declaration that stays uninitialized is an unsupported pointer state, not a technical failure"() {
        given:
        def path = path([
                con("p != NULL"),
                new PathOperation.Declare("q", new PointerValue.UninitializedPtr()),
                der("p.key")], [initial(), runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.UNSUPPORTED_SEMANTICS
        def failure = (TestDataGenerationResult.Failure) result
        failure.reason() == FailureReason.UNSUPPORTED_POINTER_STATE
        failure.diagnostic().contains("uninitialized pointer")
    }

    def "a use of an uninitialized pointer at the target is reported as unsupported for generation"() {
        given:
        def path = path([
                new PathOperation.Declare("q", new PointerValue.UninitializedPtr()),
                der("q.key")], [runtime(), target()])

        when:
        def result = new GeneratedTestDataGenerator().generate(path)

        then:
        result.status() == Status.UNSUPPORTED_SEMANTICS
        ((TestDataGenerationResult.Failure) result).reason() == FailureReason.UNSUPPORTED_POINTER_STATE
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
