package heapmapper.frontend

import heapmapper.cpg.CpgEdge
import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgNode
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.CpgPathElement
import heapmapper.extractor.CpgPathExtractor
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.extractor.CpgToPathTranslator
import heapmapper.extractor.OperationPhase
import heapmapper.mapper.AddressMapper
import heapmapper.model.FieldModel
import heapmapper.model.PathOperation
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import spock.lang.Requires
import spock.lang.Specification

import java.nio.file.Path

class JoernIntegrationSpec extends Specification {

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "exports a version 1 slice from an arbitrary struct C source"() {
        given:
        def source = Path.of("examples/source/artifact.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(
            source,
            new TargetPoint("inspect_artifact", new SourceLocation(source.toString(), 10, 16))
        ))

        then:
        result instanceof SourceAnalysisResult.Success
        def slice = ((SourceAnalysisResult.Success) result).slice()
        slice.schemaVersion() == 1
        slice.types()*.name() == ["Artifact"]
        slice.types()[0].fields()*.name() == ["payload", "following"]
        slice.method().parameters()*.name() == ["root"]
        slice.nodes()*.kind() == [CpgNode.Kind.CONTROL, CpgNode.Kind.TARGET]
        slice.nodes()[0].expression() instanceof CpgExpression.Binary
        slice.nodes()[0].expression().operator() == CpgExpression.BinaryOperator.NOT_EQUALS
        slice.nodes()[1].fieldAccesses()*.fieldName() == ["payload"]
        slice.edges()*.kind() == [CpgEdge.Kind.CFG, CpgEdge.Kind.CONTROL]
        slice.edges()*.branch() == [
            CpgEdge.BranchPolarity.TRUE,
            CpgEdge.BranchPolarity.TRUE
        ]

        and:
        def structure = new CpgStructureExtractor().extract(slice)
        structure.name() == "Artifact"
        structure.fields() == [
            FieldModel.intField("payload"),
            FieldModel.pointerField("following", "Artifact")
        ]
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "extracts and translates an ordered UAF path from a real Joern slice"() {
        given:
        def source = Path.of("examples/source/uaf_cell.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect",
            new SourceLocation(source.toString(), 24, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def path = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            path, structure, entryPointerSymbolId(slice, path))

        then:
        result instanceof SourceAnalysisResult.Success
        structure.name() == "Cell"
        structure.fields() == [
            FieldModel.intField("value"),
            FieldModel.pointerField("next", "Cell")
        ]

        and:
        path.elements()*.kind() == [
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.POINTER_ASSIGNMENT,
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.DEALLOCATION,
            CpgPathElement.Kind.TARGET
        ]
        path.elements()*.provenance()*.location()*.line() == [11, 14, 16, 19, 22, 24]
        path.elements().findAll { it.kind() == CpgPathElement.Kind.CONTROL_PREDICATE }
            *.branchPolarity() == [
                CpgPathElement.BranchPolarity.FALSE,
                CpgPathElement.BranchPolarity.FALSE,
                CpgPathElement.BranchPolarity.FALSE
            ]
        path.elements()[1].expression() instanceof CpgExpression.Binary
        path.elements()[1].expression().operator() == CpgExpression.BinaryOperator.ASSIGN
        path.elements()[1].definitions()*.name() == ["second"]
        path.elements()[1].uses()*.name() == ["head"]
        path.elements()[4].call().name() == "free"
        path.elements()[4].call().argumentSymbolIds().size() == 1
        path.elements()[4].uses()*.name() == ["second"]
        path.targetNode().expression() instanceof CpgExpression.FieldRef
        path.targetNode().expression().fieldName() == "value"
        path.targetNode().controllingPredicateIds() == [
            path.elements()[0].nodeId(),
            path.elements()[2].nodeId(),
            path.elements()[3].nodeId()
        ]
        path.targetNode().dataDependencyIds() == [path.elements()[1].nodeId()]
        path.targetNode().provenance().location() == target.location()

        and:
        translated.document().entryPointer() == "head"
        translated.document().targetFunction() == "inspect"
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Constraint("second != NULL"),
            new PathOperation.Constraint("second.value == 42"),
            new PathOperation.Free("second"),
            new PathOperation.Deref("second.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance()[4].location().line() == 22
        translated.provenance().findAll {
            it.phase() == OperationPhase.INITIAL_STATE_CONSTRAINT
        }*.operationIndex() == [0]

        and: "backend analysis observes runtime free before the target, not an initial free"
        def mapping = new AddressMapper("head", "inspect", structure)
            .processPath(translated.document().operations())
        mapping.status() == ResultStatus.VIOLATION
        mapping.violationKind() == ViolationKind.USE_AFTER_FREE
        mapping.terminalOperationIndex() == 5
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "translates a fully supported guarded source path for AddressMapper"() {
        given:
        def source = Path.of("examples/source/guarded_cell.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect_guarded",
            new SourceLocation(source.toString(), 19, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            extracted, structure, entryPointerSymbolId(slice, extracted))
        def mapping = new AddressMapper("head", "inspect_guarded", structure)
            .processPath(translated.document().operations())

        then:
        result instanceof SourceAnalysisResult.Success
        extracted.elements()*.provenance()*.location()*.line() == [10, 13, 16, 19]
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Constraint("head.next != NULL"),
            new PathOperation.Constraint("head.value == 7"),
            new PathOperation.Deref("head.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance()*.location()*.line() == [10, 13, 16, 19]

        and:
        mapping.status() == ResultStatus.SAFE
        mapping.env()["head"] != null
        mapping.pointerLinks()[mapping.env()["head"]]["next"] != null
        mapping.numericValues()[mapping.env()["head"]]["value"] == 7
    }

    private static String entryPointerSymbolId(def slice, def path) {
        def parameter = slice.method().parameters().find { it.pointerDepth() == 1 }
        assert parameter != null
        def symbols = path.elements().collectMany { it.definitions() + it.uses() }
            .findAll { it.declarationId() == parameter.id() }
            .unique { it.id() }
        assert symbols.size() == 1
        symbols.first().id()
    }
}
