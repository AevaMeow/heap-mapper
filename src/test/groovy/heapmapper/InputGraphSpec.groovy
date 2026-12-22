package heapmapper

import com.fasterxml.jackson.databind.ObjectMapper
import heapmapper.graph.InputGraphValidator as Validator
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class InputGraphSpec extends Specification {
    @TempDir Path temp
    def json = new ObjectMapper()

    // Synthetic observations exercise only validator semantics, not generation.
    static Map node(String id, String a = null, String b = null) {
        [id:id, type:'Cell', integers:[value:7], pointers:[a:a, b:b]]
    }
    static Map graph(String root, List nodes) {
        [root_variable:'head',root:root,objects:nodes,structure:[name:'Cell',fields:[
            [name:'value',kind:'INT',target:null],[name:'a',kind:'POINTER',target:'Cell'],[name:'b',kind:'POINTER',target:'Cell']]]]
    }

    def 'well-formed #label has independent task assessment'() {
        when:
        def result = Validator.inspect(json.valueToTree(graph(root, nodes)))
        def task = Validator.evaluate(result, json.valueToTree(requirements))

        then:
        result.assessment().status().name() == 'VALID'
        result.facts().objects() == nodes.size()
        result.facts().reachable() == reachable
        result.facts().sharedTarget() == shared
        result.facts().cycle() == cycle
        task.status().name() == expected

        where:
        label            | root | nodes                                 | reachable | shared | cycle | requirements                      | expected
        'singleton'      | 'x'  | [node('x')]                           | 1         | false  | false | [shape:'LINEAR_LIST']             | 'VALID'
        'chain'          | 'x'  | [node('y'),node('x','y')]             | 2         | false  | false | [shape:'LINEAR_LIST']             | 'VALID'
        'bounded chain'  | 'x'  | [node('x','y'),node('y')]             | 2         | false  | false | [max_objects:1]                   | 'INVALID'
        'null root'      | null | []                                    | 0         | false  | false | [allow_null_root:true]            | 'VALID'
        'nonnull task'   | null | []                                    | 0         | false  | false | [allow_null_root:false]           | 'INVALID'
        'two slots'      | 'x'  | [node('x','y','y'),node('y')]         | 2         | true   | false | [allow_shared:true]               | 'VALID'
        'no sharing'     | 'x'  | [node('x','y','y'),node('y')]         | 2         | true   | false | [allow_shared:false]              | 'INVALID'
        'cycle allowed'  | 'x'  | [node('x','y'),node('y','x')]         | 2         | false  | true  | [allow_cycles:true]               | 'VALID'
        'cycle excluded' | 'x'  | [node('x','y'),node('y','x')]         | 2         | false  | true  | [allow_cycles:false]              | 'INVALID'
        'unreachable'    | null | [node('x','x')]                       | 0         | false  | true  | [shape:'ROOT_REACHABLE']          | 'INVALID'
        'tree not list'  | 'x'  | [node('x','y','z'),node('y'),node('z')]| 3        | false  | false | [shape:'LINEAR_LIST']             | 'INVALID'
        'unknown shape'  | 'x'  | [node('x')]                           | 1         | false  | false | [shape:'BALANCED_TREE']           | 'UNSUPPORTED'
        'bad policy'     | 'x'  | [node('x')]                           | 1         | false  | false | [allow_cycles:'false']            | 'TECHNICAL_ERROR'
    }

    def 'invalid representation reports #rule for #label'() {
        given:
        def input = graph('x', [node('x')])
        change(input)

        when:
        def result = Validator.inspect(json.valueToTree(input))

        then:
        result.assessment().status().name() == 'INVALID'
        rule in result.assessment().issues()*.rule()
        result.facts() == null

        where:
        label            | change                                                | rule
        'missing root'   | { it.root = 'absent' }                                | 'root_reference'
        'dangling edge'  | { it.objects[0].pointers.a = 'absent' }               | 'field_reference'
        'duplicate id'   | { it.objects << node('x') }                           | 'object_identity'
        'object type'    | { it.objects[0].type = 'Other' }                      | 'object_type'
        'integer string' | { it.objects[0].integers.value = '7' }                | 'field_value'
        'wide integer'   | { it.objects[0].integers.value = 2147483648L }        | 'field_value'
        'numeric ref'    | { it.objects[0].pointers.a = 0 }                      | 'field_value'
        'omitted link'   | { it.objects[0].pointers.remove('a') }                | 'field_set'
        'extra scalar'   | { it.objects[0].integers.other = 1 }                  | 'field_set'
        'omitted root'   | { it.remove('root') }                                 | 'declaration'
        'repeated field' | { it.structure.fields << it.structure.fields[0] }     | 'declaration'
    }

    def 'the task may pin an independently supplied schema'() {
        given:
        def input = graph('x', [node('x')])
        def inspected = Validator.inspect(json.valueToTree(input))
        def expected = input.structure
        expect:
        Validator.evaluate(inspected,json.valueToTree([structure:expected])).status().name() == 'VALID'
        when:
        expected.fields[0].name = 'key'
        then:
        Validator.evaluate(inspected,json.valueToTree([structure:expected])).status().name() == 'INVALID'
    }

    def 'CLI saves explicit #status for #label even without any package or replay'() {
        given:
        def file = temp.resolve('test-data.json')
        def out = temp.resolve('out')
        if (contents != null) Files.writeString(file, contents)
        when:
        def code = Main.run(['validate-graph',file.toString(),'--output-dir',out.toString()] as String[])
        def report = json.readValue(out.resolve('validation-report.json').toFile(), Map)
        then:
        code == 1
        report.status == status
        report.representation.issues
        report.task.status == 'NOT_EVALUATED'
        where:
        label         | contents                           | status
        'no graph'    | null                               | 'NOT_EVALUATED'
        'truncated'   | '{"root":'                         | 'INVALID'
        'duplicate'   | '{"root":null,"root":"a"}'         | 'INVALID'
        'trailing'    | '{} {}'                            | 'INVALID'
        'incomplete'  | '{}'                               | 'INVALID'
    }
}
