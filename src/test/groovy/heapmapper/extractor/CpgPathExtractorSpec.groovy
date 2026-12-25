package heapmapper.extractor

import heapmapper.cpg.CpgEdge
import heapmapper.cpg.DeclarationFacts
import heapmapper.cpg.DeclarationFacts.Declaration
import heapmapper.cpg.DeclarationFacts.Kind
import heapmapper.cpg.DeclarationFacts.Status
import heapmapper.cpg.DeclarationFacts.Storage
import heapmapper.cpg.DeclarationFacts
import heapmapper.cpg.DeclarationFacts.Declaration
import heapmapper.cpg.DeclarationFacts.Kind
import heapmapper.cpg.DeclarationFacts.Status
import heapmapper.cpg.DeclarationFacts.Storage
import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgMethod
import heapmapper.cpg.CpgNode
import heapmapper.cpg.CpgSlice
import heapmapper.cpg.CpgTarget
import heapmapper.cpg.CpgTypeDecl
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import spock.lang.Specification

import java.time.Duration

import java.time.Duration

import static heapmapper.cpg.CpgEdge.BranchPolarity.FALSE
import static heapmapper.cpg.CpgEdge.BranchPolarity.NONE
import static heapmapper.cpg.CpgEdge.BranchPolarity.TRUE
import static heapmapper.extractor.CpgPathElement.BranchPolarity.UNCONDITIONAL
import static heapmapper.extractor.UnsupportedCpgPathException.Reason

class CpgPathExtractorSpec extends Specification {

    private static final String FILE = "fixture.c"
    private static final String TYPE = "type:Cell"
    private static final CpgNode.Symbol P = symbol("p", "parameter:p", 1)
    private static final CpgNode.Symbol X = symbol("x", "node:local:x", 1)

    def "keeps a NULL guard predicate and requires its false branch"() {
        given:
        def guard = control("guard", 10, binary(
            CpgExpression.BinaryOperator.EQUALS,
            ref(P),
            new CpgExpression.NullLiteral()
        ), [P])
        def target = target("target", 12, field(P, "value"), [P])

        when:
        def path = extract([guard, target], [
            cfg(guard, target, FALSE), controlEdge(guard, target, FALSE)
        ], target)

        then:
        path.elements()*.kind() == [
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.TARGET
        ]
        path.elements()[0].expression() == guard.expression()
        path.elements()[0].branchPolarity() == CpgPathElement.BranchPolarity.FALSE
        path.targetNode().controllingPredicateIds() == [guard.id()]
    }

    def "keeps a positive guard predicate and requires its true branch"() {
        given:
        def guard = control("guard", 10, binary(
            CpgExpression.BinaryOperator.NOT_EQUALS,
            ref(P),
            new CpgExpression.NullLiteral()
        ), [P])
        def target = target("target", 11, field(P, "value"), [P])

        when:
        def path = extract([guard, target], [
            cfg(guard, target, TRUE), controlEdge(guard, target, TRUE)
        ], target)

        then:
        path.elements()[0].expression() == guard.expression()
        path.elements()[0].branchPolarity() == CpgPathElement.BranchPolarity.TRUE
    }

    def "preserves integer disequality with false branch polarity"() {
        given:
        def guard = control("guard", 10, binary(
            CpgExpression.BinaryOperator.NOT_EQUALS,
            field(P, "value"),
            new CpgExpression.IntegerLiteral(42)
        ), [P])
        def target = target("target", 12, field(P, "value"), [P])

        when:
        def path = extract([guard, target], [
            cfg(guard, target, FALSE), controlEdge(guard, target, FALSE)
        ], target)

        then:
        path.elements()[0].expression() == guard.expression()
        path.elements()[0].branchPolarity() == CpgPathElement.BranchPolarity.FALSE
    }

    def "preserves pointer assignment dependency from source field to target field"() {
        given:
        def local = local(X)
        def assignment = assignment("assign", 10, X, field(P, "next"), [P])
        def target = target("target", 11, field(X, "value"), [X])

        when:
        def path = extract([local, assignment, target], [
            cfg(assignment, target, NONE), data(assignment, target, X)
        ], target)

        then:
        path.elements()*.kind() == [
            CpgPathElement.Kind.POINTER_ASSIGNMENT,
            CpgPathElement.Kind.TARGET
        ]
        with(path.elements()[0].expression() as CpgExpression.Binary) {
            left() == ref(X)
            right() == field(P, "next")
        }
        path.dataDependencies() == [
            new ExtractedCpgPath.DataDependency(assignment.id(), target.id(), X.id())
        ]
        path.targetNode().dataDependencyIds() == [assignment.id()]
    }

    def "keeps the declaration of each local pointer and no element for its declaration node"() {
        given:
        def local = local(X)
        def assignment = assignment("assign", 10, X, field(P, "next"), [P])
        def target = target("target", 11, field(X, "value"), [X])

        when:
        def path = extract([local, assignment, target], [
            cfg(assignment, target, NONE), data(assignment, target, X)
        ], target)

        then:
        path.declarations() == [(X.id()): new ExtractedCpgPath.Declaration(local.location(), false)]
        path.elements()*.nodeId() == [assignment.id(), target.id()]
        path.elements()*.kind() == [
            CpgPathElement.Kind.POINTER_ASSIGNMENT,
            CpgPathElement.Kind.TARGET
        ]
    }

    def "a local pointer is initialized only when an assignment in the slice is not located at its destination"() {
        given:
        def local = local(X)
        def initializer = node("init", CpgNode.Kind.ASSIGNMENT, 10,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(X), field(P, "next")),
            null, [occurrence(X, new SourceLocation(FILE, 10, 11))], [P], fields(field(P, "next")))
        def statement = node("later", CpgNode.Kind.ASSIGNMENT, 12,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(X), ref(P)),
            null, [occurrence(X, new SourceLocation(FILE, 12, 1))], [P], [])
        def target = target("target", 13, field(X, "value"), [X])

        when:
        def path = extract([local, initializer, statement, target], [
            cfg(initializer, statement, NONE), cfg(statement, target, NONE),
            data(statement, target, X)
        ], target)

        then:
        path.declarations() == [(X.id()): new ExtractedCpgPath.Declaration(local.location(), true)]

        when:
        def plain = node("plain", CpgNode.Kind.ASSIGNMENT, 12,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(X), ref(P)),
            null, [X], [P], [])
        def unlocated = extract([local, plain, target], [cfg(plain, target, NONE)], target)

        then:
        unlocated.declarations() == [(X.id()): new ExtractedCpgPath.Declaration(local.location(), false)]
    }

    def "a slice without local declarations yields no declarations"() {
        given:
        def guard = control("guard", 10, binary(
            CpgExpression.BinaryOperator.NOT_EQUALS,
            ref(P),
            new CpgExpression.NullLiteral()
        ), [P])
        def target = target("target", 11, field(P, "value"), [P])

        when:
        def path = extract([guard, target], [
            cfg(guard, target, TRUE), controlEdge(guard, target, TRUE)
        ], target)

        then:
        path.declarations().isEmpty()

        and: "the five-argument construction of a path carries no declarations"
        new ExtractedCpgPath(new TargetPoint("inspect", target.location()), path.targetNode(),
                path.elements(), path.dataDependencies(), path.controlDependencies()).declarations().isEmpty()
    }

    def "declaration facts #source are attached to the local of the slice"() {
        given:
        def local = local(X)
        def assignment = assignment("assign", 10, X, field(P, "next"), [P])
        def target = target("target", 11, field(X, "value"), [X])
        def input = slice([local, assignment, target], [
            cfg(assignment, target, NONE), data(assignment, target, X)
        ], target)
        def point = new TargetPoint("inspect", target.location())
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, declarations)

        when:
        def path = new CpgPathExtractor().extract(input, point, facts)

        then:
        path.declarations()[X.id()] ==
                new ExtractedCpgPath.Declaration(local.location(), initialized, ExtractedCpgPath.Declaration.Storage.valueOf(storage))

        where:
        source                                     | declarations                                                                                                   | initialized | storage
        "of a static local"                        | [fact("inspect", "x", 9, Storage.STATIC, true, 9)]                                                              | true        | "STATIC"
        "of an automatic local"                    | [fact("inspect", "x", 9, Storage.AUTOMATIC, false, 9)]                                                          | false       | "AUTOMATIC"
        "found by the start line of a declaration" | [fact("inspect", "x", 10, Storage.STATIC, false, 9)]                                                            | false       | "STATIC"
        "ambiguous for two locals on one line"     | [fact("inspect", "x", 9, Storage.STATIC, true, 9), fact("inspect", "x", 9, Storage.AUTOMATIC, false, 9)]        | false       | "UNKNOWN"
        "of another function"                      | [fact("other", "x", 9, Storage.STATIC, true, 9)]                                                                | false       | "UNKNOWN"
        "of an unsupported storage class"          | [fact("inspect", "x", 9, Storage.EXTERN, true, 9)]                                                              | true        | "UNKNOWN"
        "of a parameter with the same name"        | [new Declaration("inspect", Kind.PARAMETER, "x", "Cell *", Storage.STATIC, true, 9, 1, 9, 1)]                  | false       | "UNKNOWN"
    }

    def "the initializer that the slice shows structurally is #structural when the declaration facts are #facts"() {
        given:
        def local = local(X)
        def definition = node(id, CpgNode.Kind.ASSIGNMENT, 10,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(X), field(P, "next")),
            null, [occurrence(X, new SourceLocation(FILE, 10, column))], [P], fields(field(P, "next")))
        def target = target("target", 11, field(X, "value"), [X])
        def input = slice([local, definition, target], [
            cfg(definition, target, NONE), data(definition, target, X)
        ], target)
        def point = new TargetPoint("inspect", target.location())
        def source = facts == DeclarationFacts.NONE
                ? (DeclarationFacts) facts
                : new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO,
                        [fact("inspect", "x", 9, Storage.AUTOMATIC, witnessed, 9)])

        expect:
        new CpgPathExtractor().extract(input, point, source).declarations()[X.id()] ==
                new ExtractedCpgPath.Declaration(local.location(), structural, ExtractedCpgPath.Declaration.Storage.valueOf(storage))

        where:
        facts                 | id      | column | witnessed | structural | storage
        DeclarationFacts.NONE | "init"  | 11     | false     | true       | "UNKNOWN"
        DeclarationFacts.NONE | "assign" | 1      | false     | false      | "UNKNOWN"
        "available"           | "init"  | 11     | true      | true       | "AUTOMATIC"
        "available"           | "assign" | 1      | false     | false      | "AUTOMATIC"
        "available"           | "init"  | 11     | false     | false      | "AUTOMATIC"
        "available"           | "assign" | 1      | true      | true       | "AUTOMATIC"
    }

    def "orders free before the target without treating it as initial state"() {
        given:
        def free = callNode("free", 10, CpgNode.Kind.DEALLOCATION,
            new CpgNode.Call("free", "free", CpgNode.CallKind.FREE, [P.id()]), [P])
        def target = target("target", 11, field(P, "value"), [P])

        when:
        def path = extract([free, target], [cfg(free, target, NONE)], target)

        then:
        path.elements()*.kind() == [
            CpgPathElement.Kind.DEALLOCATION,
            CpgPathElement.Kind.TARGET
        ]
        path.elements()[0].category() == CpgPathElement.Category.RUNTIME_EVENT
        path.elements()[0].branchPolarity() == UNCONDITIONAL
        path.elements()[0].uses() == [P]
    }

    def "preserves a field write followed by a field read"() {
        given:
        def write = node(
            "write", CpgNode.Kind.FIELD_WRITE, 10,
            binary(CpgExpression.BinaryOperator.ASSIGN,
                field(P, "value"), new CpgExpression.IntegerLiteral(7)),
            null, [], [P], [fieldAccess(P, "value", CpgNode.AccessKind.WRITE)])
        def target = target("target", 11, field(P, "value"), [P])

        when:
        def path = extract([write, target], [
            cfg(write, target, NONE), data(write, target, P)
        ], target)

        then:
        path.elements()*.kind() == [CpgPathElement.Kind.FIELD_WRITE, CpgPathElement.Kind.TARGET]
        path.dataDependencies()*.producerId() == [write.id()]
    }

    def "classifies scalar assignment allocation and ordinary call without translation"() {
        given:
        def scalar = new CpgNode.Symbol(
            "symbol:n", "node:local:n", "n", "builtin:int", 0)
        def scalarLocal = local(scalar)
        def pointerLocal = local(X)
        def assignment = assignment(
            "scalar", 10, scalar, new CpgExpression.IntegerLiteral(7), [])
        def allocation = node(
            "allocation", CpgNode.Kind.ALLOCATION, 11, null,
            new CpgNode.Call("calloc", "calloc", CpgNode.CallKind.MALLOC, []),
            [X], [], [])
        def call = ordinaryCall("observe", 12)
        def target = target("target", 13, field(P, "value"), [P])

        when:
        def path = extract([scalarLocal, pointerLocal, assignment, allocation, call, target], [
            cfg(assignment, allocation, NONE),
            cfg(allocation, call, NONE),
            cfg(call, target, NONE)
        ], target)

        then:
        path.elements()*.kind() == [
            CpgPathElement.Kind.SCALAR_ASSIGNMENT,
            CpgPathElement.Kind.ALLOCATION,
            CpgPathElement.Kind.CALL,
            CpgPathElement.Kind.TARGET
        ]
        path.elements()[1].call().name() == "calloc"
        path.elements()[1].definitions() == [X]
    }

    def "rejects unknown selected branch polarity"() {
        given:
        def guard = control("guard", 10, binary(
            CpgExpression.BinaryOperator.EQUALS,
            ref(P),
            new CpgExpression.NullLiteral()
        ), [P])
        def target = target("target", 12, field(P, "value"), [P])

        when:
        extract([guard, target], [
            cfg(guard, target, CpgEdge.BranchPolarity.UNKNOWN),
            controlEdge(guard, target, CpgEdge.BranchPolarity.UNKNOWN)
        ], target)

        then:
        def error = thrown(UnsupportedCpgPathException)
        error.reason() == Reason.UNKNOWN_BRANCH_POLARITY
    }

    def "rejects an ambiguous target location"() {
        given:
        def importedTarget = target("imported", 40, field(P, "value"), [P])
        def first = node("first", CpgNode.Kind.FIELD_READ, 30, field(P, "value"),
            null, [], [P], [fieldAccess(P, "value", CpgNode.AccessKind.READ)])
        def second = node("second", CpgNode.Kind.FIELD_READ, 30, field(P, "next"),
            null, [], [P], [fieldAccess(P, "next", CpgNode.AccessKind.READ)])
        def slice = slice([first, second, importedTarget], [], importedTarget)

        when:
        new CpgPathExtractor().extract(slice,
            new TargetPoint("inspect", new SourceLocation(FILE, 30, null)))

        then:
        def error = thrown(UnsupportedCpgPathException)
        error.reason() == Reason.AMBIGUOUS_TARGET
        error.reasonCode() == "AMBIGUOUS_TARGET"
    }

    def "rejects multiple CFG paths to one target"() {
        given:
        def start = ordinaryCall("start", 10)
        def left = ordinaryCall("left", 11)
        def right = ordinaryCall("right", 12)
        def target = target("target", 13, field(P, "value"), [P])

        when:
        extract([start, left, right, target], [
            cfg(start, left, NONE), cfg(start, right, NONE),
            cfg(left, target, NONE), cfg(right, target, NONE)
        ], target)

        then:
        def error = thrown(UnsupportedCpgPathException)
        error.reason() == Reason.AMBIGUOUS_CFG_PATH
    }

    def "rejects a target-relevant CFG loop"() {
        given:
        def first = ordinaryCall("first", 10)
        def second = ordinaryCall("second", 11)
        def target = target("target", 12, field(P, "value"), [P])

        when:
        extract([first, second, target], [
            cfg(first, second, NONE), cfg(second, first, NONE), cfg(second, target, NONE)
        ], target)

        then:
        def error = thrown(UnsupportedCpgPathException)
        error.reason() == Reason.LOOPS_UNSUPPORTED
    }

    def "rejects an interprocedural data producer"() {
        given:
        def producer = callNode("producer", 5, CpgNode.Kind.CALL,
            new CpgNode.Call("produce", "produce", CpgNode.CallKind.NORMAL, []), [], "other.c")
        def target = target("target", 12, field(P, "value"), [P])

        when:
        extract([producer, target], [data(producer, target, P)], target)

        then:
        def error = thrown(UnsupportedCpgPathException)
        error.reason() == Reason.INTERPROCEDURAL_FLOW
    }

    def "rejects a missing target"() {
        given:
        def target = target("target", 12, field(P, "value"), [P])
        def input = slice([target], [], target)

        when:
        new CpgPathExtractor().extract(input,
            new TargetPoint("inspect", new SourceLocation(FILE, 99, 1)))

        then:
        def error = thrown(UnsupportedCpgPathException)
        error.reason() == Reason.TARGET_NOT_FOUND
    }

    def "rejects an unsupported relevant construct"() {
        given:
        def unsupported = node("other", CpgNode.Kind.OTHER, 10, null, null, [], [], [])
        def target = target("target", 11, field(P, "value"), [P])

        when:
        extract([unsupported, target], [cfg(unsupported, target, NONE)], target)

        then:
        def error = thrown(UnsupportedCpgPathException)
        error.reason() == Reason.UNSUPPORTED_RELEVANT_CONSTRUCT
    }

    private static ExtractedCpgPath extract(
        List<CpgNode> nodes,
        List<CpgEdge> edges,
        CpgNode target
    ) {
        new CpgPathExtractor().extract(slice(nodes, edges, target))
    }

    private static CpgSlice slice(List<CpgNode> nodes, List<CpgEdge> edges, CpgNode target) {
        def point = new TargetPoint("inspect", target.location())
        new CpgSlice(
            CpgSlice.CURRENT_SCHEMA_VERSION,
            new CpgTarget(point, target.id()),
            new CpgMethod(
                "method:inspect", "inspect", "inspect", "builtin:void",
                new SourceLocation(FILE, 5, 1),
                [new CpgMethod.Parameter("parameter:p", "p", TYPE, 1, 0,
                    new SourceLocation(FILE, 5, 14))]
            ),
            [cellType()],
            nodes,
            edges
        )
    }

    private static CpgTypeDecl cellType() {
        new CpgTypeDecl(TYPE, "Cell", CpgTypeDecl.Kind.STRUCT,
            new SourceLocation(FILE, 1, 1), [
                new CpgTypeDecl.Field("value", CpgTypeDecl.FieldKind.INTEGER,
                    "builtin:int", null, 0, new SourceLocation(FILE, 2, 9)),
                new CpgTypeDecl.Field("next", CpgTypeDecl.FieldKind.POINTER,
                    "${TYPE}:pointer:1", TYPE, 1, new SourceLocation(FILE, 3, 11))
            ])
    }

    private static Declaration fact(
            String function, String name, int line, Storage storage, boolean initialized, int startLine) {
        new Declaration(function, Kind.LOCAL, name, "Cell *", storage, initialized, line, 1, startLine, 1)
    }

    private static CpgNode.Symbol occurrence(CpgNode.Symbol symbol, SourceLocation location) {
        new CpgNode.Symbol(symbol.id(), symbol.declarationId(), symbol.name(), symbol.typeId(),
                symbol.pointerDepth(), location)
    }

    private static CpgNode local(CpgNode.Symbol local) {
        node(local.declarationId() - "node:", CpgNode.Kind.LOCAL, 9,
            null, null, [local], [], [])
    }

    private static CpgNode control(
        String id,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> uses
    ) {
        node(id, CpgNode.Kind.CONTROL, line, expression, null, [], uses, fields(expression))
    }

    private static CpgNode assignment(
        String id,
        int line,
        CpgNode.Symbol destination,
        CpgExpression source,
        List<CpgNode.Symbol> uses
    ) {
        node(id, CpgNode.Kind.ASSIGNMENT, line,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(destination), source),
            null, [destination], uses, fields(source))
    }

    private static CpgNode target(
        String id,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> uses
    ) {
        node(id, CpgNode.Kind.TARGET, line, expression, null, [], uses, fields(expression))
    }

    private static CpgNode ordinaryCall(String id, int line) {
        callNode(id, line, CpgNode.Kind.CALL,
            new CpgNode.Call(id, id, CpgNode.CallKind.NORMAL, []), [])
    }

    private static CpgNode callNode(
        String id,
        int line,
        CpgNode.Kind kind,
        CpgNode.Call call,
        List<CpgNode.Symbol> uses,
        String file = FILE
    ) {
        node(id, kind, line, null, call, [], uses, [], file)
    }

    private static CpgNode node(
        String id,
        CpgNode.Kind kind,
        int line,
        CpgExpression expression,
        CpgNode.Call call,
        List<CpgNode.Symbol> definitions,
        List<CpgNode.Symbol> uses,
        List<CpgNode.FieldAccess> accesses,
        String file = FILE
    ) {
        new CpgNode("node:${id}", kind, id, null,
            new SourceLocation(file, line, 1), definitions, uses, accesses, expression, call)
    }

    private static CpgNode.Symbol symbol(
        String name,
        String declaration,
        int pointerDepth
    ) {
        new CpgNode.Symbol("symbol:${name}", declaration, name, TYPE, pointerDepth)
    }

    private static CpgExpression.SymbolRef ref(CpgNode.Symbol symbol) {
        new CpgExpression.SymbolRef(symbol.id())
    }

    private static CpgExpression.FieldRef field(CpgNode.Symbol base, String name) {
        new CpgExpression.FieldRef(base.id(), name, TYPE,
            name == "next" ? "${TYPE}:pointer:1" : "builtin:int")
    }

    private static CpgExpression.Binary binary(
        CpgExpression.BinaryOperator operator,
        CpgExpression left,
        CpgExpression right
    ) {
        new CpgExpression.Binary(operator, left, right)
    }

    private static List<CpgNode.FieldAccess> fields(CpgExpression expression) {
        if (expression instanceof CpgExpression.FieldRef) {
            def field = expression as CpgExpression.FieldRef
            return [new CpgNode.FieldAccess(field.baseSymbolId(), field.fieldName(),
                field.ownerTypeId(), field.resultTypeId(), CpgNode.AccessKind.READ)]
        }
        if (expression instanceof CpgExpression.Binary) {
            def binary = expression as CpgExpression.Binary
            return fields(binary.left()) + fields(binary.right())
        }
        []
    }

    private static CpgNode.FieldAccess fieldAccess(
        CpgNode.Symbol base,
        String name,
        CpgNode.AccessKind access
    ) {
        new CpgNode.FieldAccess(base.id(), name, TYPE,
            name == "next" ? "${TYPE}:pointer:1" : "builtin:int", access)
    }

    private static CpgEdge cfg(CpgNode source, CpgNode target, CpgEdge.BranchPolarity branch) {
        new CpgEdge(source.id(), target.id(), CpgEdge.Kind.CFG, branch, null)
    }

    private static CpgEdge controlEdge(
        CpgNode source,
        CpgNode target,
        CpgEdge.BranchPolarity branch
    ) {
        new CpgEdge(source.id(), target.id(), CpgEdge.Kind.CONTROL, branch, null)
    }

    private static CpgEdge data(CpgNode source, CpgNode target, CpgNode.Symbol symbol) {
        new CpgEdge(source.id(), target.id(), CpgEdge.Kind.DATA, NONE, symbol.id())
    }
}
