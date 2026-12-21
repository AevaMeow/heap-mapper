package heapmapper

import heapmapper.mapper.AddressMapper
import heapmapper.model.InfeasiblePathException
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.parser.PathParser
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

class PointerDeclarationSpec extends Specification {

    private static final def UNINITIALIZED = new PointerValue.UninitializedPtr()
    private static final def NULL = new PointerValue.NullPtr()
    private static final def UNKNOWN = new PointerValue.UnknownPtr()

    def "a declaration is parsed with the initial state #state"() {
        when:
        def operations = PathParser.parseOperationsFromString(
                '{"path": [{"op": "declare", "var": "q", "state": "' + state + '"}]}')

        then:
        operations == [new PathOperation.Declare("q", expected)]

        where:
        state          | expected
        "uninitialized"| UNINITIALIZED
        "null"         | NULL
        "unknown"      | UNKNOWN
    }

    def "a declaration with #description is rejected by the parser"() {
        when:
        PathParser.parseOperationsFromString(json)

        then:
        thrown(IllegalArgumentException)

        where:
        description             | json
        "no variable"           | '{"path": [{"op": "declare", "state": "null"}]}'
        "no initial state"      | '{"path": [{"op": "declare", "var": "q"}]}'
        "an unsupported state"  | '{"path": [{"op": "declare", "var": "q", "state": "zero"}]}'
        "a non-textual state"   | '{"path": [{"op": "declare", "var": "q", "state": 0}]}'
    }

    def "a declaration operation rejects #description"() {
        when:
        new PathOperation.Declare(variable, initial)

        then:
        thrown(IllegalArgumentException)

        where:
        description                     | variable | initial
        "an invalid variable name"      | "p.next" | UNINITIALIZED
        "the reserved NULL name"        | "NULL"   | UNINITIALIZED
        "a known object as initial state" | "q"    | new PointerValue.KnownPtr(1)
    }

    def "a declaration operation requires its arguments"() {
        when:
        new PathOperation.Declare("q", null)

        then:
        thrown(NullPointerException)
    }

    def "documents without declarations are parsed as before"() {
        given:
        def json = '''
            [
              {"op": "constraint", "expr": "p != NULL"},
              {"op": "assign", "lhs": "x", "rhs": "p.next"},
              {"op": "malloc", "var": "m"},
              {"op": "free", "var": "x"},
              {"op": "deref", "expr": "p.key"}
            ]
        '''

        expect:
        PathParser.parseOperationsFromString(json) == [
            new PathOperation.Constraint("p != NULL"),
            new PathOperation.Assign("x", "p.next"),
            new PathOperation.Malloc("m"),
            new PathOperation.Free("x"),
            new PathOperation.Deref("p.key")]
    }

    def "a declaration with the state #state is kept as the initial state of the variable"() {
        when:
        def result = new AddressMapper().processPath(
                [new PathOperation.Declare("q", state), con("p != NULL")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables()["q"].is(expected)
        result.variables()["p"] == new PointerValue.KnownPtr(1)
        result.objects().keySet() == [1] as Set

        where:
        state          | expected
        UNINITIALIZED  | UNINITIALIZED
        NULL           | NULL
        UNKNOWN        | UNKNOWN
    }

    def "legacy views accept the declaration state #state"() {
        given:
        def result = new AddressMapper().processPath(
                [new PathOperation.Declare("q", state), con("p != NULL")])

        expect:
        result.env() == legacyEnv

        where:
        state    | legacyEnv
        NULL     | [p: 1, q: null]
        UNKNOWN  | [p: 1]
    }

    def "legacy views refuse a result that still holds an uninitialized declaration"() {
        given:
        def result = new AddressMapper().processPath(
                [new PathOperation.Declare("q", UNINITIALIZED), con("p != NULL")])

        when:
        result.env()

        then:
        def error = thrown(heapmapper.model.LegacyRepresentationException)
        error.message.contains("uninitialized pointer")
    }

    def "a declared unknown pointer is constrained like an undeclared one"() {
        when:
        def result = new AddressMapper().processPath([
                new PathOperation.Declare("q", UNKNOWN), con("q != NULL"), con("q != p"),
                con("p != NULL"), der("q.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [q: new PointerValue.KnownPtr(1), p: new PointerValue.KnownPtr(2)]
        result.env() == [p: 2, q: 1]
        result.inputAddresses() == [1, 2] as Set
    }

    def "two variables declared unknown stay equal and undetermined until one is constrained"() {
        given:
        def mapper = new AddressMapper()

        when:
        def before = mapper.processPath([
                new PathOperation.Declare("a", UNKNOWN), new PathOperation.Declare("b", UNKNOWN),
                con("a == b")])

        then:
        before.status() == ResultStatus.SAFE
        before.variables()["a"] instanceof PointerValue.UnknownPtr
        before.variables()["b"] instanceof PointerValue.UnknownPtr
        before.env() == [:]
        before.objects().isEmpty()

        when:
        def after = mapper.processPath([con("a != NULL")])

        then:
        after.status() == ResultStatus.SAFE
        after.variables()["a"] == new PointerValue.KnownPtr(1)
        after.variables()["b"] == new PointerValue.KnownPtr(1)
        after.env() == [a: 1, b: 1]
    }

    def "a declared NULL pointer is usable and can be reassigned"() {
        when:
        def result = new AddressMapper().processPath([
                new PathOperation.Declare("x", NULL), con("x == NULL"),
                con("p != NULL"), asgn("x", "p"), con("x != NULL"), der("x.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [x: new PointerValue.KnownPtr(1), p: new PointerValue.KnownPtr(1)]
        result.objects().keySet() == [1] as Set
    }

    def "repeated assignments keep the last assigned value"() {
        when:
        def result = new AddressMapper().processPath([
                new PathOperation.Declare("q", NULL), con("p != NULL"), con("r != NULL"),
                con("p != r"), asgn("q", "p"), asgn("q", "r")])

        then:
        result.status() == ResultStatus.SAFE
        result.variables()["p"] == new PointerValue.KnownPtr(1)
        result.variables()["r"] == new PointerValue.KnownPtr(2)
        result.variables()["q"] == new PointerValue.KnownPtr(2)
    }

    def "each returned result preserves the state of its own point of the path"() {
        given:
        def mapper = new AddressMapper()

        when:
        def declared = mapper.processPath([new PathOperation.Declare("q", NULL), con("p != NULL")])
        def first = mapper.processPath([asgn("q", "p")])
        def second = mapper.processPath([con("r != NULL"), con("r != p"), asgn("q", "r")])

        then:
        declared.variables()["q"] == NULL
        declared.inputAddresses() == [1] as Set
        first.variables()["q"] == new PointerValue.KnownPtr(1)
        first.inputAddresses() == [1] as Set
        second.variables()["q"] == new PointerValue.KnownPtr(2)
        second.inputAddresses() == [1, 2] as Set

        and:
        declared.variables()["q"] == NULL
        first.variables()["q"] == new PointerValue.KnownPtr(1)
    }

    def "a variable cannot be declared twice"() {
        when:
        new AddressMapper().processPath([
                new PathOperation.Declare("q", NULL), con("p != NULL"),
                new PathOperation.Declare("q", UNKNOWN)])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("declared twice")
    }

    def "a variable cannot be declared after it was #description"() {
        when:
        new AddressMapper().processPath(prefix + [new PathOperation.Declare(variable, state)])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("used before its declaration")

        where:
        description                       | prefix                                       | variable | state
        "constrained"                     | [con("p != NULL")]                           | "p"      | UNKNOWN
        "assigned"                        | [con("p != NULL"), asgn("x", "p")]           | "x"      | NULL
        "compared with another pointer"   | [con("x == y")]                              | "x"      | UNKNOWN
        "declared unequal to another"     | [con("x != y")]                              | "y"      | UNKNOWN
    }

    def "a path without declarations produces no unknown or uninitialized variables"() {
        when:
        def result = new AddressMapper().processPath([
                con("p != NULL"), asgn("x", "p.next"), con("x.key == 5")])

        then:
        result.variables().keySet() == ["p", "x"] as Set
        result.variables().values().every { it instanceof PointerValue.KnownPtr }
    }

    def "a declared NULL pointer follows the ordinary alias rules after an assignment"() {
        when:
        new AddressMapper().processPath([
                new PathOperation.Declare("q", NULL), con("p != NULL"), asgn("q", "p"), con("q != p")])

        then:
        thrown(InfeasiblePathException)
    }

    @spock.lang.TempDir
    Path directory

    def "the legacy CLI generates a harness for a document with a NULL declaration"() {
        given:
        def input = directory.resolve("path.json")
        def output = directory.resolve("test.c")
        Files.writeString(input, '''
            {"path": [
              {"op": "declare", "var": "x", "state": "null"},
              {"op": "constraint", "expr": "p != NULL"}
            ]}
        ''')

        expect:
        Main.run([input.toString(), "--out", output.toString()] as String[]) == 0
        Files.readString(output).contains("Node *p = n1;")
    }

    def "the legacy CLI reports an input with an uninitialized declaration as an error, not a crash"() {
        given:
        def input = directory.resolve("path.json")
        def output = directory.resolve("test.c")
        Files.writeString(input, '''
            {"path": [
              {"op": "declare", "var": "x", "state": "uninitialized"},
              {"op": "constraint", "expr": "p != NULL"}
            ]}
        ''')

        expect:
        Main.run([input.toString(), "--out", output.toString()] as String[]) == 2
        !Files.exists(output)
    }

    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
}
