package heapmapper.execution

import com.fasterxml.jackson.databind.ObjectMapper
import heapmapper.cpg.SourceLocation
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.generator.GeneratedTestData
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.GeneratedTestDataValidator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.graph.InputGraphValidator
import heapmapper.model.FieldModel
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.StructureModel
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION

class ExportedInputGraphSpec extends Specification {

    def json = new ObjectMapper()

    def "the exported graph of a generated #label is one valid observation with the same objects and links"() {
        given:
        def path = path(structure, operations, phases)
        def data = ((TestDataGenerationResult.Success) new GeneratedTestDataGenerator().generate(path)).testData()

        when:
        new GeneratedTestDataValidator().validateStructure(data)
        def heap = json.readValue(json.writeValueAsBytes(ControlArtifactExport.initialHeap(data)), Map)
        def inspection = InputGraphValidator.inspect(json.valueToTree(heap))

        then:
        inspection.assessment().status() == InputGraphValidator.Status.VALID
        inspection.facts().objects() == count
        inspection.facts().reachable() == count
        inspection.facts().nullRoot() == (count == 0)
        inspection.facts().cycle() == cycle
        inspection.facts().sharedTarget() == shared
        heap.root_variable == "p"
        heap.root == (data.root() instanceof GeneratedTestData.ObjectReference
                ? ((GeneratedTestData.ObjectReference) data.root()).objectId() : null)
        heap.objects*.id == data.objects()*.id()
        heap.objects*.pointers == data.objects().collect { object ->
            object.pointerFields().collectEntries { field, value ->
                [(field): value instanceof GeneratedTestData.ObjectReference
                        ? ((GeneratedTestData.ObjectReference) value).objectId() : null]
            }
        }
        heap.objects*.integers == data.objects().collect { object ->
            object.scalarFields().collectEntries { field, value -> [(field): value.value()] }
        }

        where:
        label               | structure | operations                                                                       | phases                             | count | cycle | shared
        "empty input"       | NODE      | [con("p == NULL"), deref("p.key")]                                               | [INITIAL, TARGET]                  | 0     | false | false
        "singly linked list"| NODE      | [con("p != NULL"), assign("second", "p.next"), assign("third", "second.next"),
                            con("third.key == 9"), deref("third.key")]                                          | [INITIAL, RUNTIME, RUNTIME, RUNTIME, TARGET] | 3 | false | false
        "doubly linked list"| PAIR      | [con("p != NULL"), assign("second", "p.next"), con("second != NULL"),
                            con("second.prev == p"), con("second.next == NULL"), deref("second.value")]            | [INITIAL, RUNTIME, RUNTIME, RUNTIME, RUNTIME, TARGET] | 2 | true | false
        "binary tree"       | TREE      | [con("p != NULL"), con("p.left != NULL"), con("p.right != NULL"),
                            con("p.left != p.right"), deref("p.value")]                                         | [INITIAL, INITIAL, INITIAL, INITIAL, TARGET] | 3 | false | false
        "tree with a shared child" | TREE | [con("p != NULL"), con("p.left != NULL"), con("p.right == p.left"),
                            deref("p.value")]                                                                    | [INITIAL, INITIAL, INITIAL, TARGET] | 2     | false | true
        "self-reference"    | NODE      | [con("p != NULL"), con("p.next == p"), deref("p.key")]                           | [INITIAL, INITIAL, TARGET]         | 1     | true  | false
        "two-object cycle"  | NODE      | [con("p != NULL"), assign("second", "p.next"), con("second.next == p"),
                            deref("second.key")]                                                                  | [INITIAL, RUNTIME, RUNTIME, TARGET] | 2     | true  | false
    }

    private static final OperationPhase INITIAL = INITIAL_STATE_CONSTRAINT
    private static final OperationPhase RUNTIME = RUNTIME_PATH_OPERATION
    private static final OperationPhase TARGET = TARGET_OPERATION

    private static final StructureModel NODE = StructureModel.defaultNode()
    private static final StructureModel PAIR = new StructureModel("Pair", [
            FieldModel.intField("value"),
            FieldModel.pointerField("next", "Pair"),
            FieldModel.pointerField("prev", "Pair")])
    private static final StructureModel TREE = new StructureModel("Tree", [
            FieldModel.intField("value"),
            FieldModel.pointerField("left", "Tree"),
            FieldModel.pointerField("right", "Tree")])

    private static ExtractedPath path(StructureModel structure, List<PathOperation> operations, List<OperationPhase> phases) {
        def document = new PathDocument(structure, "p", "inspect", operations)
        def provenance = phases.withIndex().collect { phase, index ->
            new OperationProvenance(index as int, phase, new SourceLocation("fixture.c", index + 1, 1),
                    "inspect", ["node:${index}".toString()], operations[index].toString(),
                    "test operation ${index}".toString())
        }
        new ExtractedPath(document, provenance)
    }

    private static PathOperation con(String value) { new PathOperation.Constraint(value) }
    private static PathOperation assign(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation deref(String value) { new PathOperation.Deref(value) }
}
