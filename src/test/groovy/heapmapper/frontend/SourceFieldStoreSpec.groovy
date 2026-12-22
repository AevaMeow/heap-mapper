package heapmapper.frontend

import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.execution.ExecutableTestResult
import heapmapper.extractor.CpgPathExtractor
import heapmapper.extractor.CpgPathElement
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.extractor.CpgToPathTranslator
import heapmapper.extractor.EntryPointerSymbolResolver
import heapmapper.extractor.OperationPhase
import heapmapper.generator.GeneratedTestData
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import heapmapper.pipeline.SourceTargetExecutionOrchestrator
import heapmapper.pipeline.SourceTargetExecutionResult
import spock.lang.Requires
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT

@Requires({ System.getProperty("heapmapper.joern.cli") != null })
class SourceFieldStoreSpec extends Specification {

    private static final def UNINITIALIZED = new PointerValue.UninitializedPtr()
    private static final def DEFAULT_NULL = new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)
    private static final def DEFAULT_ZERO = new GeneratedTestData.ScalarValue(0, UNCONSTRAINED_DEFAULT)

    def "changing the information field of a node leaves the input value unconstrained"() {
        given:
        def run = analyze("store_value.c", "inspect_store_value", 14, 11)

        expect:
        run.path.elements()*.kind() == [
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.FIELD_WRITE,
            CpgPathElement.Kind.TARGET
        ]
        run.path.elements()[1].provenance().diagnosticCode() == "head->value = 7"
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Assign("head.value", "7"),
            new PathOperation.Deref("head.value")
        ]
        run.translated.provenance()*.phase() == [
            INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION
        ]
        run.success.mapping().status() == ResultStatus.SAFE
        run.success.mapping().inputStructure()[1].scalarFields() == [:]
        run.success.mapping().object(1).scalarFields() == [value: 7]
        run.success.testData().objects()*.id() == ["object_1"]
        run.success.testData().objects()[0].scalarFields()["value"] == DEFAULT_ZERO
    }

    def "changing a link between existing nodes keeps the stored link out of the input"() {
        given:
        def run = analyze("relink_head.c", "inspect_relink", 15, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Assign("head.next", "head"),
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Deref("second.value")
        ]
        run.success.mapping().status() == ResultStatus.SAFE
        run.success.mapping().inputStructure()[1].pointerFields() == [:]
        run.success.mapping().object(1).pointerFields() == [next: new PointerValue.KnownPtr(1)]
        run.success.mapping().env() == [head: 1, second: 1]
        run.success.testData().objects()*.id() == ["object_1"]
        run.success.testData().objects()[0].pointerFields()["next"] == DEFAULT_NULL
    }

    def "sequential stores to one field keep the last stored value"() {
        given:
        def run = analyze("store_sequence.c", "inspect_store_sequence", 16, 11)

        expect:
        run.path.elements()*.kind() == [
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.FIELD_WRITE,
            CpgPathElement.Kind.FIELD_WRITE,
            CpgPathElement.Kind.POINTER_ASSIGNMENT,
            CpgPathElement.Kind.TARGET
        ]
        run.path.elements()[3].dataDependencyIds() == [
            run.path.elements()[1].nodeId(), run.path.elements()[2].nodeId()
        ]
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Assign("head.next", "NULL"),
            new PathOperation.Assign("head.next", "head"),
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Deref("second.value")
        ]
        run.success.mapping().status() == ResultStatus.SAFE
        run.success.mapping().inputStructure()[1].pointerFields() == [:]
        run.success.mapping().object(1).pointerFields() == [next: new PointerValue.KnownPtr(1)]
        run.success.mapping().env() == [head: 1, second: 1]
        run.success.testData().objects()*.id() == ["object_1"]
    }

    def "swapping links keeps every object and describes the chain before the swap"() {
        given:
        def run = analyze("swap_links.c", "inspect_swap", 20, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Constraint("head.next != NULL"),
            new PathOperation.Declare("first", UNINITIALIZED),
            new PathOperation.Assign("first", "head.next"),
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "first.next"),
            new PathOperation.Assign("head.next", "second"),
            new PathOperation.Assign("first.next", "head"),
            new PathOperation.Deref("second.value")
        ]
        run.translated.provenance()*.location()*.line() == [9, 12, 16, 16, 17, 17, 18, 19, 20]

        and: "the input is the original chain head -> first -> second"
        def data = run.success.testData()
        data.objects()*.id() == ["object_1", "object_2", "object_3"]
        ((GeneratedTestData.ObjectReference) data.objects()[0].pointerFields()["next"]).objectId() == "object_2"
        ((GeneratedTestData.ObjectReference) data.objects()[1].pointerFields()["next"]).objectId() == "object_3"
        data.objects()[2].pointerFields()["next"] == DEFAULT_NULL
        run.success.mapping().inputStructure().values()*.pointerFields() == [
            [next: new PointerValue.KnownPtr(2)],
            [next: new PointerValue.KnownPtr(3)],
            [:]
        ]

        and: "the current state is head -> second and first -> head"
        run.success.mapping().status() == ResultStatus.SAFE
        run.success.mapping().objects().values()*.pointerFields() == [
            [next: new PointerValue.KnownPtr(3)],
            [next: new PointerValue.KnownPtr(1)],
            [:]
        ]
        run.success.mapping().env() == [head: 1, first: 2, second: 3]
    }

    def "a store through an alias is read through another variable"() {
        given:
        def run = analyze("store_alias.c", "inspect_store_alias", 19, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Constraint("head.next != NULL"),
            new PathOperation.Declare("node", UNINITIALIZED),
            new PathOperation.Assign("node", "head.next"),
            new PathOperation.Assign("node.value", "3"),
            new PathOperation.Declare("again", UNINITIALIZED),
            new PathOperation.Assign("again", "head.next"),
            new PathOperation.Deref("again.value")
        ]
        run.success.mapping().status() == ResultStatus.SAFE
        run.success.mapping().env() == [head: 1, node: 2, again: 2]
        run.success.mapping().inputStructure()[2].scalarFields() == [:]
        run.success.mapping().object(2).scalarFields() == [value: 3]
        run.success.testData().objects()*.id() == ["object_1", "object_2"]
        run.success.testData().objects()[1].scalarFields()["value"] == DEFAULT_ZERO
    }

    def "a predicate on a stored field is checked against the stored value"() {
        given:
        def run = analyze("store_predicate.c", "inspect_store_predicate", 17, 11)

        expect:
        run.translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Assign("head.value", "7"),
            new PathOperation.Constraint("head.value == 7"),
            new PathOperation.Deref("head.next")
        ]
        run.translated.provenance()*.phase() == [
            INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
            RUNTIME_PATH_OPERATION, TARGET_OPERATION
        ]
        run.success.mapping().status() == ResultStatus.SAFE
        run.success.mapping().constraints() == ["head != NULL", "head.value == 7"]
        run.success.mapping().inputStructure()[1].scalarFields() == [:]
        run.success.testData().objects()[0].scalarFields()["value"] == DEFAULT_ZERO
    }

    def "repeated generation of one stored path gives the same input and replay"() {
        given:
        def first = analyze("swap_links.c", "inspect_swap", 20, 11).success
        def second = analyze("swap_links.c", "inspect_swap", 20, 11).success

        expect:
        first.testData() == second.testData()
        first.testData().metadata().replayStatus() == ResultStatus.SAFE
        first.testData().metadata().operationProvenance()*.phase() ==
            second.testData().metadata().operationProvenance()*.phase()
        first.mapping().objects() == second.mapping().objects()
        first.mapping().inputStructure() == second.mapping().inputStructure()
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null &&
        Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "a swapped chain reaches the target on a sanitized run"() {
        given:
        def source = Path.of("examples/source/swap_links.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
                Path.of(System.getProperty("heapmapper.joern.cli")))

        when:
        def prepared
        try (def session = frontend.openSession(source)) {
            def targets = session.discover().candidates()*.target()
            prepared = new SourceTargetBatchOrchestrator().process(session.analyzeAll(targets))
        }
        def executed = new SourceTargetExecutionOrchestrator().process(prepared).entries().find {
            it.target().location().line() == 20
        }

        then:
        executed.target() == new TargetPoint("inspect_swap",
            new SourceLocation(source.toString(), 20, 11))
        executed.generatedObjectCount() == 3
        executed.preparationStatus() == SourceTargetBatchResult.Status.GENERATED
        executed.status() == SourceTargetExecutionResult.Status.EXECUTED
        executed.compilationStatus() == SourceTargetExecutionResult.CompilationStatus.SUCCEEDED
        executed.runStatus() == SourceTargetExecutionResult.RunStatus.COMPLETED
        executed.execution().status() == ExecutableTestResult.Status.TARGET_REACHED
        executed.targetReachStatus() == SourceTargetExecutionResult.TargetReachStatus.REACHED
        executed.sanitizerStatus() == SourceTargetExecutionResult.SanitizerStatus.NOT_REPORTED
    }

    private Map<String, Object> analyze(String file, String function, int line, int column) {
        def source = Path.of("examples/source/" + file).toAbsolutePath()
        def target = new TargetPoint(function, new SourceLocation(source.toString(), line, column))
        def frontend = new JoernSourceFrontend(
                Path.of(System.getProperty("heapmapper.joern.cli")))
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        assert result instanceof SourceAnalysisResult.Success
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def path = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
                path, structure,
                new EntryPointerSymbolResolver().resolve(slice, path).symbolId())
        def generation = new GeneratedTestDataGenerator().generate(translated)
        assert generation instanceof TestDataGenerationResult.Success
        [path: path, translated: translated, success: (TestDataGenerationResult.Success) generation]
    }
}
