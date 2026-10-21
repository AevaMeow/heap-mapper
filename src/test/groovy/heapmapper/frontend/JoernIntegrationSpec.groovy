package heapmapper.frontend

import heapmapper.cpg.CpgEdge
import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgNode
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.model.FieldModel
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
        slice.edges()*.kind() == [CpgEdge.Kind.CONTROL]
        slice.edges()*.branch() == [CpgEdge.BranchPolarity.TRUE]

        and:
        def structure = new CpgStructureExtractor().extract(slice)
        structure.name() == "Artifact"
        structure.fields() == [
            FieldModel.intField("payload"),
            FieldModel.pointerField("following", "Artifact")
        ]
    }
}
