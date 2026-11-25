package heapmapper.extractor

import heapmapper.cpg.CpgEdge
import heapmapper.cpg.OperationFlowGraph
import heapmapper.cpg.SourceLocation
import spock.lang.Specification

class DynamicObjectSequenceAnalyzerSpec extends Specification {

    private static final String ENTRY = "cfg:entry"
    private static final String EXIT = "cfg:exit"
    private static final SourceLocation METHOD_LOCATION = location(1)

    def "confirms field read after free and exposes the final target"() {
        given:
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 10, "p", ["def:p"])
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 11, "p", ["def:p"])
        def graph = graph(
            [parameter("p", "def:p")],
            [free, read],
            edges(ENTRY, "free", "read", EXIT)
        )

        when:
        def results = new DynamicObjectSequenceAnalyzer().analyze(graph)

        then:
        results.size() == 1
        with(results.first()) {
            sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE
            outcome() == DynamicObjectSequenceResult.Outcome.VIOLATION
            status() == DynamicObjectSequenceResult.Status.CONFIRMED
            sharedDefinitionRoots() == ["def:p"]
            finalTarget().function() == "inspect"
            finalTarget().location() == location(11)
        }
    }

    def "confirms read before free as a safe control"() {
        given:
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 10, "p", ["def:p"])
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 11, "p", ["def:p"])

        when:
        def results = new DynamicObjectSequenceAnalyzer().analyze(graph(
            [parameter("p", "def:p")], [read, free], edges(ENTRY, "read", "free", EXIT)))

        then:
        results*.sequence() == [DynamicObjectSequenceResult.Sequence.FIELD_READ_BEFORE_FREE]
        results*.outcome() == [DynamicObjectSequenceResult.Outcome.SAFE_CONTROL]
        results*.status() == [DynamicObjectSequenceResult.Status.CONFIRMED]
    }

    def "confirms double free through a direct alias"() {
        given:
        def alias = assignment("alias", 9, "q", "def:q", "p", ["def:p"])
        def first = operation("first", OperationFlowGraph.Operation.Kind.FREE, 10, "q", ["def:q"])
        def target = operation("target", OperationFlowGraph.Operation.Kind.FREE, 11, "p", ["def:p"])
        def definitions = [
            parameter("p", "def:p"),
            new OperationFlowGraph.Definition(
                "def:q", "node:q", "symbol:q",
                OperationFlowGraph.Definition.Origin.ALIAS, ["def:p"], "alias")
        ]

        when:
        def results = new DynamicObjectSequenceAnalyzer().analyze(graph(
            definitions, [alias, first, target], edges(ENTRY, "alias", "first", "target", EXIT),
            [symbol("p", OperationFlowGraph.Symbol.Kind.PARAMETER),
             symbol("q", OperationFlowGraph.Symbol.Kind.LOCAL)]))

        then:
        results.find { it.sequence() == DynamicObjectSequenceResult.Sequence.DOUBLE_FREE }.status() ==
            DynamicObjectSequenceResult.Status.CONFIRMED
    }

    def "keeps different pointer definitions potential without disequality evidence"() {
        given:
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 10, "p", ["def:p"])
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 11, "q", ["def:q"])

        when:
        def result = new DynamicObjectSequenceAnalyzer().analyze(graph(
            [parameter("p", "def:p"), parameter("q", "def:q")],
            [free, read],
            edges(ENTRY, "free", "read", EXIT),
            [symbol("p", OperationFlowGraph.Symbol.Kind.PARAMETER),
             symbol("q", OperationFlowGraph.Symbol.Kind.PARAMETER)])).first()

        then:
        result.status() == DynamicObjectSequenceResult.Status.POTENTIAL
        result.sharedDefinitionRoots().isEmpty()
    }

    def "marks a sequence in independent branches as potential"() {
        given:
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 10, "p", ["def:p"])
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 12, "p", ["def:p"])
        def cfg = [
            edge(ENTRY, "free"),
            edge(ENTRY, "read"),
            edge("free", "read"),
            edge("free", EXIT),
            edge("read", EXIT)
        ]

        when:
        def result = new DynamicObjectSequenceAnalyzer().analyze(
            graph([parameter("p", "def:p")], [free, read], cfg)).first()

        then:
        result.sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE
        result.status() == DynamicObjectSequenceResult.Status.POTENTIAL
    }

    def "does not order operations in opposite branches"() {
        given:
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 10, "p", ["def:p"])
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 12, "p", ["def:p"])
        def cfg = [edge(ENTRY, "free"), edge(ENTRY, "read"), edge("free", EXIT), edge("read", EXIT)]

        expect:
        new DynamicObjectSequenceAnalyzer().analyze(
            graph([parameter("p", "def:p")], [free, read], cfg)).isEmpty()
    }

    def "respects reassignment between free and field read"() {
        given:
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 10, "p", ["def:p"])
        def assignment = assignment("assign", 11, "p", "def:p2", "q", ["def:q"])
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 12, "p", ["def:p2"])
        def definitions = [
            parameter("p", "def:p"),
            parameter("q", "def:q"),
            new OperationFlowGraph.Definition(
                "def:p2", "node:p2", "symbol:p",
                OperationFlowGraph.Definition.Origin.ALIAS, ["def:q"], "assign")
        ]

        when:
        def result = new DynamicObjectSequenceAnalyzer().analyze(graph(
            definitions,
            [free, assignment, read],
            edges(ENTRY, "free", "assign", "read", EXIT),
            [symbol("p", OperationFlowGraph.Symbol.Kind.PARAMETER),
             symbol("q", OperationFlowGraph.Symbol.Kind.PARAMETER)])).first()

        then:
        result.status() == DynamicObjectSequenceResult.Status.POTENTIAL
        result.sharedDefinitionRoots().isEmpty()
    }

    def "skips unreachable operations and preserves undetermined identity"() {
        given:
        def unknown = new OperationFlowGraph.Definition(
            "def:unknown", "node:unknown", "symbol:p",
            OperationFlowGraph.Definition.Origin.UNKNOWN, [], "assign")
        def assignment = assignment("assign", 9, "p", "def:unknown", null, [])
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 10, "p", ["def:unknown"])
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 11, "p", ["def:unknown"])
        def deadRead = operation(
            "dead", OperationFlowGraph.Operation.Kind.FIELD_READ, 20, "p", ["def:unknown"], false)

        when:
        def results = new DynamicObjectSequenceAnalyzer().analyze(graph(
            [unknown], [assignment, free, read, deadRead],
            edges(ENTRY, "assign", "free", "read", EXIT)))

        then:
        results.size() == 1
        results.first().status() == DynamicObjectSequenceResult.Status.UNDETERMINED
        results.first().target().id() == "read"
    }

    def "reports an unsupported free expression before a field-read target"() {
        given:
        def free = new OperationFlowGraph.Operation(
            "free", "node:free", OperationFlowGraph.Operation.Kind.FREE,
            OperationFlowGraph.Operation.Support.UNSUPPORTED, "free(p->next)", location(10),
            true, null, [], null, null, null, "COMPLEX_FREE_ARGUMENT")
        def read = operation(
            "read", OperationFlowGraph.Operation.Kind.FIELD_READ, 11, "p", ["def:p"])

        when:
        def result = new DynamicObjectSequenceAnalyzer().analyze(graph(
            [parameter("p", "def:p")], [free, read], edges(ENTRY, "free", "read", EXIT)
        )).first()

        then:
        result.sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE
        result.status() == DynamicObjectSequenceResult.Status.UNSUPPORTED
        result.reason() == "COMPLEX_FREE_ARGUMENT"
    }

    def "reports repeated execution of one free as loop-unsupported"() {
        given:
        def free = operation("free", OperationFlowGraph.Operation.Kind.FREE, 10, "p", ["def:p"])
        def cfg = [edge(ENTRY, "free"), edge("free", "free"), edge("free", EXIT)]

        when:
        def result = new DynamicObjectSequenceAnalyzer().analyze(
            graph([parameter("p", "def:p")], [free], cfg)).first()

        then:
        result.sequence() == DynamicObjectSequenceResult.Sequence.DOUBLE_FREE
        result.status() == DynamicObjectSequenceResult.Status.UNSUPPORTED
        result.reason().startsWith("LOOPS_UNSUPPORTED")
    }

    def "does not call a read-before-free pair safe when the read follows another free"() {
        given:
        def firstFree = operation("first", OperationFlowGraph.Operation.Kind.FREE, 9, "p", ["def:p"])
        def read = operation("read", OperationFlowGraph.Operation.Kind.FIELD_READ, 10, "p", ["def:p"])
        def secondFree = operation("second", OperationFlowGraph.Operation.Kind.FREE, 11, "p", ["def:p"])

        when:
        def results = new DynamicObjectSequenceAnalyzer().analyze(graph(
            [parameter("p", "def:p")], [firstFree, read, secondFree],
            edges(ENTRY, "first", "read", "second", EXIT)))

        then:
        results.any { it.sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE }
        !results.any { it.sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_BEFORE_FREE }
    }

    private static OperationFlowGraph graph(
        List<OperationFlowGraph.Definition> definitions,
        List<OperationFlowGraph.Operation> operations,
        List<OperationFlowGraph.CfgEdge> cfgEdges,
        List<OperationFlowGraph.Symbol> symbols = [symbol("p", OperationFlowGraph.Symbol.Kind.PARAMETER)]
    ) {
        new OperationFlowGraph(
            1,
            "fixture.c",
            new OperationFlowGraph.Method(
                "method:inspect", "inspect", "inspect", METHOD_LOCATION, ENTRY, EXIT),
            symbols,
            definitions,
            operations,
            cfgEdges
        )
    }

    private static OperationFlowGraph.Definition parameter(String name, String definitionId) {
        new OperationFlowGraph.Definition(
            definitionId,
            "node:${name}".toString(),
            "symbol:${name}".toString(),
            OperationFlowGraph.Definition.Origin.PARAMETER_INPUT,
            [],
            null
        )
    }

    private static OperationFlowGraph.Symbol symbol(String name, OperationFlowGraph.Symbol.Kind kind) {
        new OperationFlowGraph.Symbol(
            "symbol:${name}".toString(),
            "node:${name}".toString(),
            kind,
            name,
            "Cell*",
            1,
            METHOD_LOCATION
        )
    }

    private static OperationFlowGraph.Operation operation(
        String id,
        OperationFlowGraph.Operation.Kind kind,
        int line,
        String symbol,
        List<String> definitions,
        boolean reachable = true
    ) {
        new OperationFlowGraph.Operation(
            id,
            "node:${id}".toString(),
            kind,
            OperationFlowGraph.Operation.Support.SUPPORTED,
            id,
            location(line),
            reachable,
            "symbol:${symbol}".toString(),
            definitions,
            kind == OperationFlowGraph.Operation.Kind.FIELD_READ ? "value" : null,
            null,
            null,
            null
        )
    }

    private static OperationFlowGraph.Operation assignment(
        String id,
        int line,
        String destination,
        String producedDefinition,
        String source,
        List<String> reachingDefinitions
    ) {
        new OperationFlowGraph.Operation(
            id,
            "node:${id}".toString(),
            OperationFlowGraph.Operation.Kind.POINTER_ASSIGNMENT,
            source == null ? OperationFlowGraph.Operation.Support.UNSUPPORTED :
                OperationFlowGraph.Operation.Support.SUPPORTED,
            id,
            location(line),
            true,
            source == null ? null : "symbol:${source}".toString(),
            reachingDefinitions,
            null,
            "symbol:${destination}".toString(),
            producedDefinition,
            source == null ? "UNSUPPORTED_ASSIGNMENT_SOURCE" : null
        )
    }

    private static List<OperationFlowGraph.CfgEdge> edges(String... nodes) {
        (0..<(nodes.length - 1)).collect { edge(nodes[it], nodes[it + 1]) }
    }

    private static OperationFlowGraph.CfgEdge edge(String source, String target) {
        new OperationFlowGraph.CfgEdge(source, target, CpgEdge.BranchPolarity.NONE)
    }

    private static SourceLocation location(int line) {
        new SourceLocation("fixture.c", line, 1)
    }
}
