package heapmapper.extractor

import heapmapper.cpg.CpgEdge
import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgMethod
import heapmapper.cpg.CpgNode
import heapmapper.cpg.CpgSlice
import heapmapper.cpg.CpgTarget
import heapmapper.cpg.CpgTypeDecl
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import spock.lang.Specification

import static heapmapper.cpg.CpgEdge.BranchPolarity.NONE
import static heapmapper.cpg.CpgEdge.BranchPolarity.TRUE
import static heapmapper.extractor.EntryPointerResolutionException.Reason.AMBIGUOUS_ENTRY_SYMBOL
import static heapmapper.extractor.EntryPointerResolutionException.Reason.MULTIPLE_ENTRY_POINTER_ORIGINS

class EntryPointerSymbolResolverSpec extends Specification {

    private static final String FILE = "entry-pointer.c"
    private static final String TYPE = "type:Cell"
    private static final CpgNode.Symbol P = symbol("symbol:p", "parameter:p", "p")

    def "resolves the sole pointer parameter by declaration identity"() {
        given:
        def target = target("target", 12, field(P, "value"), [P])
        def slice = slice([parameter("parameter:p", "p", 0)],
            [target], [], target)

        when:
        def resolution = resolve(slice)

        then:
        resolution.parameter().id() == "parameter:p"
        resolution.parameter().index() == 0
        resolution.symbol() == P
        resolution.symbolId() == "symbol:p"
    }

    def "selects the only referenced pointer parameter instead of the first one"() {
        given:
        def second = symbol("symbol:second", "parameter:second", "second")
        def target = target("target", 12, field(second, "value"), [second])
        def slice = slice([
            parameter("parameter:first", "first", 0),
            parameter("parameter:second", "second", 1)
        ], [target], [], target)

        expect:
        resolve(slice).parameter().id() == "parameter:second"
        resolve(slice).symbol() == second
    }

    def "preserves the parameter origin through a local alias"() {
        given:
        def alias = symbol("symbol:alias", "node:local", "alias")
        def local = node("node:local", CpgNode.Kind.LOCAL, 9,
            null, [alias], [], [])
        def assignment = node("node:assign", CpgNode.Kind.ASSIGNMENT, 10,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(alias), ref(P)),
            [alias], [P], [])
        def target = target("node:target", 12, field(alias, "value"), [alias])
        def slice = slice([parameter("parameter:p", "p", 0)],
            [local, assignment, target], [
                cfg(assignment, target, NONE),
                data(assignment, target, alias)
            ], target)

        when:
        def resolution = resolve(slice)

        then:
        resolution.parameter().id() == "parameter:p"
        resolution.symbol() == P
    }

    def "rejects multiple symbol identities for one entry parameter"() {
        given:
        def duplicate = symbol("symbol:p:duplicate", "parameter:p", "p")
        def guard = control("node:guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(P), new CpgExpression.NullLiteral()), [P])
        def target = target("node:target", 12, field(duplicate, "value"), [duplicate])
        def slice = slice([parameter("parameter:p", "p", 0)],
            [guard, target], [cfg(guard, target, TRUE), control(guard, target, TRUE)], target)

        when:
        resolve(slice)

        then:
        def error = thrown(EntryPointerResolutionException)
        error.reason() == AMBIGUOUS_ENTRY_SYMBOL
        error.category() == EntryPointerResolutionException.Category.TECHNICAL_FAILURE
        error.message.contains("symbol:p")
        error.message.contains("symbol:p:duplicate")
    }

    def "rejects a path that depends on two independent pointer parameters"() {
        given:
        def other = symbol("symbol:other", "parameter:other", "other")
        def guard = control("node:guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS, ref(P), ref(other)), [P, other])
        def target = target("node:target", 12, field(P, "value"), [P])
        def slice = slice([
            parameter("parameter:p", "p", 0),
            parameter("parameter:other", "other", 1)
        ], [guard, target], [cfg(guard, target, TRUE), control(guard, target, TRUE)], target)

        when:
        resolve(slice)

        then:
        def error = thrown(EntryPointerResolutionException)
        error.reason() == MULTIPLE_ENTRY_POINTER_ORIGINS
        error.category() == EntryPointerResolutionException.Category.UNSUPPORTED
    }

    private static EntryPointerResolution resolve(CpgSlice slice) {
        def path = new CpgPathExtractor().extract(slice)
        new EntryPointerSymbolResolver().resolve(slice, path)
    }

    private static CpgSlice slice(
        List<CpgMethod.Parameter> parameters,
        List<CpgNode> nodes,
        List<CpgEdge> edges,
        CpgNode target
    ) {
        def point = new TargetPoint("inspect", target.location())
        new CpgSlice(
            CpgSlice.CURRENT_SCHEMA_VERSION,
            new CpgTarget(point, target.id()),
            new CpgMethod("method:inspect", "inspect", "inspect", "builtin:void",
                new SourceLocation(FILE, 5, 1), parameters),
            [cellType()],
            nodes,
            edges)
    }

    private static CpgMethod.Parameter parameter(String id, String name, int index) {
        new CpgMethod.Parameter(id, name, TYPE, 1, index,
            new SourceLocation(FILE, 5, 14 + index * 8))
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

    private static CpgNode.Symbol symbol(String id, String declaration, String name) {
        new CpgNode.Symbol(id, declaration, name, TYPE, 1)
    }

    private static CpgNode target(
        String id,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> uses
    ) {
        node(id, CpgNode.Kind.TARGET, line, expression, [], uses, fields(expression))
    }

    private static CpgNode control(
        String id,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> uses
    ) {
        node(id, CpgNode.Kind.CONTROL, line, expression, [], uses, fields(expression))
    }

    private static CpgNode node(
        String id,
        CpgNode.Kind kind,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> definitions,
        List<CpgNode.Symbol> uses,
        List<CpgNode.FieldAccess> accesses
    ) {
        new CpgNode(id, kind, id, null, new SourceLocation(FILE, line, 1),
            definitions, uses, accesses, expression, null)
    }

    private static CpgExpression.SymbolRef ref(CpgNode.Symbol symbol) {
        new CpgExpression.SymbolRef(symbol.id())
    }

    private static CpgExpression.FieldRef field(CpgNode.Symbol symbol, String name) {
        new CpgExpression.FieldRef(symbol.id(), name, TYPE,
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

    private static CpgEdge cfg(
        CpgNode source,
        CpgNode target,
        CpgEdge.BranchPolarity branch
    ) {
        new CpgEdge(source.id(), target.id(), CpgEdge.Kind.CFG, branch, null)
    }

    private static CpgEdge control(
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
