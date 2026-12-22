package heapmapper.execution

import com.fasterxml.jackson.databind.ObjectMapper
import heapmapper.generator.GeneratedTestData as Data
import heapmapper.generator.GeneratedTestDataValidator
import heapmapper.model.FieldModel
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import spock.lang.Specification

class ControlArtifactExportSpec extends Specification {
    def 'initial heap JSON preserves a shared child and its back link without replay metadata'() {
        given:
        def link = { id -> new Data.ObjectReference(id, Data.ValueOrigin.BACKEND_WITNESS) }
        def empty = new Data.NullPointer(Data.ValueOrigin.UNCONSTRAINED_DEFAULT)
        def type = new StructureModel('Cell', ['a', 'b'].collect { FieldModel.pointerField(it, 'Cell') })
        def data = new Data('p', 'inspect', link('root'), type, [
            new Data.HeapObject('root', 'Cell', [:], [a:link('child'), b:link('child')]),
            new Data.HeapObject('child', 'Cell', [:], [a:link('root'), b:empty])
        ], new Data.GenerationMetadata(ResultStatus.SAFE, null, null, [root:18, child:39], []))
        new GeneratedTestDataValidator().validateStructure(data)

        when:
        def json = new ObjectMapper()
        def heap = json.readValue(json.writeValueAsBytes(ControlArtifactExport.initialHeap(data)), Map)

        then:
        heap.keySet() == ['structure','objects','root','root_variable'] as Set
        heap.root == 'root'
        heap.objects*.id == ['root','child']
        heap.objects*.pointers == [[a:'child', b:'child'], [a:'root', b:null]]
    }
}
