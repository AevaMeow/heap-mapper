package heapmapper

import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.parser.PathParser
import spock.lang.Specification

class ParserSpec extends Specification {

    def "parses a flat operation list"() {
        given:
        def json = '''
            [
              {"op": "constraint", "expr": "p != NULL"},
              {"op": "assign",     "lhs": "x", "rhs": "p.next"}
            ]
        '''

        when:
        def ops = PathParser.parseOperationsFromString(json)

        then:
        ops.size() == 2
        ops[0] == new PathOperation.Constraint("p != NULL")
        ops[1] == new PathOperation.Assign("x", "p.next")
    }

    def "parses a path-wrapper object"() {
        given:
        def json = '{"path": [{"op": "constraint", "expr": "p == NULL"}]}'

        when:
        def ops = PathParser.parseOperationsFromString(json)

        then:
        ops.size() == 1
        ops[0] == new PathOperation.Constraint("p == NULL")
    }

    def "parses an explicit dereference operation"() {
        given:
        def json = '[{"op": "deref", "expr": "x.key"}]'

        when:
        def ops = PathParser.parseOperationsFromString(json)

        then:
        ops == [new PathOperation.Deref("x.key")]
    }

    def "parses structure model and document metadata"() {
        given:
        def json = '''
            {
              "structure": {
                "name": "TreeNode",
                "fields": [
                  {"name": "value", "type": "int"},
                  {"name": "left", "type": "pointer", "target": "TreeNode"},
                  {"name": "right", "type": "pointer", "target": "TreeNode"}
                ]
              },
              "entry_pointer": "root",
              "target_function": "inspect_tree",
              "path": [{"op": "constraint", "expr": "root != NULL"}]
            }
        '''

        when:
        def document = PathParser.parseDocumentFromString(json)

        then:
        document.structure().name() == "TreeNode"
        document.structure().integerFields()*.name() == ["value"]
        document.structure().pointerFields()*.name() == ["left", "right"]
        document.entryPointer() == "root"
        document.targetFunction() == "inspect_tree"
        document.operations() == [new PathOperation.Constraint("root != NULL")]
    }

    def "parses object declarations and scope operations"() {
        given:
        def json = '''
            [
              {"op": "enter_scope"},
              {"op": "addr_of", "var": "local", "origin": "automatic"},
              {"op": "addr_of", "var": "cache", "origin": "static"},
              {"op": "addr_of", "var": "external", "origin": "unknown"},
              {"op": "leave_scope"}
            ]
        '''

        when:
        def ops = PathParser.parseOperationsFromString(json)

        then:
        ops == [
                new PathOperation.EnterScope(),
                new PathOperation.AddrOf("local", MemoryOrigin.AUTOMATIC),
                new PathOperation.AddrOf("cache", MemoryOrigin.STATIC),
                new PathOperation.AddrOf("external", MemoryOrigin.UNKNOWN),
                new PathOperation.LeaveScope()
        ]
    }

    def "an object declaration with the origin #origin is rejected by the parser"() {
        given:
        def json = '[{"op": "addr_of", "var": "local", "origin": "' + origin + '"}]'

        when:
        PathParser.parseOperationsFromString(json)

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("unsupported object origin")

        where:
        origin << ["heap", "Heap"]
    }

    def "an object declaration without #description is rejected by the parser"() {
        given:
        def json = '[{"op": "addr_of"' + arguments + '}]'

        when:
        PathParser.parseOperationsFromString(json)

        then:
        thrown(IllegalArgumentException)

        where:
        description           | arguments
        "a variable"          | ', "origin": "automatic"'
        "an origin"           | ', "var": "local"'
        "a non-blank origin"  | ', "var": "local", "origin": " "'
    }
    def "parses allocation and deallocation operations of every supported family"() {
        given:
        def json = '''
            [
              {"op": "malloc", "var": "a"},
              {"op": "calloc", "var": "b"},
              {"op": "new", "var": "c"},
              {"op": "new[]", "var": "d"},
              {"op": "free", "var": "a"},
              {"op": "delete", "var": "c"},
              {"op": "delete[]", "var": "d"}
            ]
        '''

        when:
        def ops = PathParser.parseOperationsFromString(json)

        then:
        ops == [
                new PathOperation.Malloc("a"),
                new PathOperation.Calloc("b"),
                new PathOperation.New("c"),
                new PathOperation.NewArray("d"),
                new PathOperation.Free("a"),
                new PathOperation.Delete("c"),
                new PathOperation.DeleteArray("d")
        ]
    }

    def "an operation of an unsupported memory manager is rejected by the parser"() {
        given:
        def json = '[{"op": "realloc", "var": "a"}]'

        when:
        PathParser.parseOperationsFromString(json)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "unsupported path operation 'realloc'"
    }
}
