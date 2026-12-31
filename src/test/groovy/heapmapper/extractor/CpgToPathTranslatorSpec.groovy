package heapmapper.extractor

import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgNode
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.mapper.AddressMapper
import heapmapper.model.FieldModel
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import spock.lang.Specification
import spock.lang.Unroll

import static heapmapper.extractor.CpgPathElement.BranchPolarity.FALSE
import static heapmapper.extractor.CpgPathElement.BranchPolarity.TRUE
import static heapmapper.extractor.CpgPathElement.BranchPolarity.UNCONDITIONAL
import static heapmapper.extractor.UnsupportedCpgTranslationException.Reason

class CpgToPathTranslatorSpec extends Specification {

    private static final String FILE = "fixture.c"
    private static final String TYPE = "type:Cell"
    private static final CpgNode.Symbol HEAD = symbol("head", "parameter:head", 1)
    private static final CpgNode.Symbol SECOND = symbol("second", "node:second", 1)
    private static final CpgNode.Symbol THIRD = symbol("third", "node:third", 1)
    private static final def UNINITIALIZED = new PointerValue.UninitializedPtr()

    @Unroll
    def "normalizes pointer predicate #operator with #polarity branch to #expected"() {
        given:
        def guard = predicate("guard", 10,
            binary(operator, ref(HEAD), new CpgExpression.NullLiteral()), polarity, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        def translated = translate([guard, target])

        then:
        translated.document().operations()[0] == new PathOperation.Constraint(expected)
        translated.provenance()[0].phase() == OperationPhase.INITIAL_STATE_CONSTRAINT

        where:
        operator                                | polarity | expected
        CpgExpression.BinaryOperator.EQUALS     | TRUE     | "head == NULL"
        CpgExpression.BinaryOperator.EQUALS     | FALSE    | "head != NULL"
        CpgExpression.BinaryOperator.NOT_EQUALS | TRUE     | "head != NULL"
        CpgExpression.BinaryOperator.NOT_EQUALS | FALSE    | "head == NULL"
    }

    def "translates integer field equality"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(HEAD, "value"), new CpgExpression.IntegerLiteral(42)), TRUE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        expect:
        translate([guard, target]).document().operations()[0] ==
            new PathOperation.Constraint("head.value == 42")
    }

    def "inverts integer field disequality on a false branch"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                field(HEAD, "value"), new CpgExpression.IntegerLiteral(42)), FALSE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        expect:
        translate([guard, target]).document().operations()[0] ==
            new PathOperation.Constraint("head.value == 42")
    }

    def "rejects integer disequality that AddressMapper cannot represent"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                field(HEAD, "value"), new CpgExpression.IntegerLiteral(42)), TRUE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        translate([guard, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNREPRESENTABLE_PATH_CONSTRAINT
        error.nodeId() == guard.nodeId()
        error.location() == guard.provenance().location()
        error.sourceConstruct() == guard.provenance().diagnosticCode()
    }

    def "rejects pointer field disequality through a guaranteed base alias"() {
        given:
        def alias = pointerAssignment("alias", 10, SECOND, ref(HEAD), [HEAD], [])
        def guard = predicate("guard", 11,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(HEAD, "next"), field(SECOND, "next")), FALSE, [HEAD, SECOND])
        guard = new CpgPathElement(
            guard.nodeId(), guard.kind(), guard.category(), guard.expression(), guard.call(),
            guard.definitions(), guard.uses(), guard.fieldAccesses(), guard.branchPolarity(),
            [alias.nodeId()], guard.controllingPredicateIds(), guard.provenance())
        def target = target("target", 12, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        translate([alias, guard, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNREPRESENTABLE_PATH_CONSTRAINT
    }

    def "rejects pointer field disequality through identical field-load origins"() {
        given:
        def firstLoad = pointerAssignment(
            "firstLoad", 10, SECOND, field(HEAD, "next"), [HEAD], [])
        def secondLoad = pointerAssignment(
            "secondLoad", 11, THIRD, field(HEAD, "next"), [HEAD], [])
        def guard = predicate("guard", 12,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(SECOND, "next"), field(THIRD, "next")), FALSE, [SECOND, THIRD])
        guard = new CpgPathElement(
            guard.nodeId(), guard.kind(), guard.category(), guard.expression(), guard.call(),
            guard.definitions(), guard.uses(), guard.fieldAccesses(), guard.branchPolarity(),
            [firstLoad.nodeId(), secondLoad.nodeId()], guard.controllingPredicateIds(),
            guard.provenance())
        def target = target("target", 13, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        translate([firstLoad, secondLoad, guard, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNREPRESENTABLE_PATH_CONSTRAINT
    }

    def "rejects an operator outside equality and disequality"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(HEAD), ref(HEAD)), TRUE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        translate([guard, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_OPERATOR
    }

    def "translates pointer field load and preserves alias dependency"() {
        given:
        def assignment = pointerAssignment("assign", 10, SECOND, field(HEAD, "next"), [HEAD], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [])

        when:
        def translated = translate([assignment, target])

        then:
        translated.document().entryPointer() == "head"
        translated.document().operations() == [
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Deref("second.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
    }

    def "describes the declaration of a local pointer and never declares the entry pointer"() {
        given:
        def assignment = pointerAssignment("assign", 10, SECOND, field(HEAD, "next"), [HEAD], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [])

        when:
        def translated = translate([assignment, target])

        then:
        def declaration = translated.provenance()[0]
        declaration.operationIndex() == 0
        declaration.phase() == OperationPhase.RUNTIME_PATH_OPERATION
        declaration.location() == translated.provenance()[1].location()
        declaration.function() == "inspect"
        declaration.cpgNodeIds() == [SECOND.declarationId(), assignment.nodeId()]
        declaration.explanation() ==
            "declaration of local pointer 'second' before ${assignment.nodeId()}"
        translated.provenance()[1].cpgNodeIds() == [assignment.nodeId()]
        translated.provenance()*.operationIndex() == [0, 1, 2]
        translated.document().operations().findAll {
            it instanceof PathOperation.Declare
        }*.var() == ["second"]
    }

    def "translates sequential definitions of one local pointer"() {
        given:
        def first = pointerAssignment("first", 10, SECOND, ref(HEAD), [HEAD], [])
        def second = pointerAssignment("second", 11, SECOND, field(HEAD, "next"),
            [HEAD], [])
        def guard = predicate("guard", 12,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(SECOND), new CpgExpression.NullLiteral()), TRUE, [SECOND])
        guard = new CpgPathElement(
            guard.nodeId(), guard.kind(), guard.category(), guard.expression(), guard.call(),
            guard.definitions(), guard.uses(), guard.fieldAccesses(), guard.branchPolarity(),
            [second.nodeId()], guard.controllingPredicateIds(), guard.provenance())
        def target = target("target", 13, field(SECOND, "value"), [SECOND],
            [second.nodeId()], [guard.nodeId()])

        when:
        def translated = translate([first, second, guard, target])
        def mapping = new AddressMapper("head", "inspect", structure())
            .processPath(translated.document().operations())

        then:
        translated.document().operations() == [
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "head"),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Constraint("second != NULL"),
            new PathOperation.Deref("second.value")
        ]
        translated.provenance()*.location()*.line() == [10, 10, 11, 12, 13]
        mapping.status() == ResultStatus.SAFE
        mapping.env() == [head: 1, second: 2]
        mapping.object(1).pointerFields() == [next: new PointerValue.KnownPtr(2)]
    }

    def "declares each local pointer once before its own first definition"() {
        given:
        def first = pointerAssignment("first", 10, SECOND, field(HEAD, "next"), [HEAD], [])
        def second = pointerAssignment("second", 11, THIRD, field(SECOND, "next"), [SECOND],
            [first.nodeId()])
        def target = target("target", 12, field(THIRD, "value"), [THIRD],
            [second.nodeId()], [])

        when:
        def translated = translate([first, second, target])

        then:
        translated.document().operations() == [
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Declare("third", UNINITIALIZED),
            new PathOperation.Assign("third", "second.next"),
            new PathOperation.Deref("third.value")
        ]
    }

    def "a local pointer initialized by #description at its declaration is not declared uninitialized"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def assignment = pointerAssignment("assign", 10, SECOND, initializer, [HEAD], [],
            true, true)
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])

        when:
        def translated = translate([guard, assignment, target])

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("second", rhs),
            new PathOperation.Deref("second.value")
        ]
        translated.provenance()[1].cpgNodeIds() == [SECOND.declarationId(), assignment.nodeId()]
        translated.provenance()[1].explanation() ==
            "declaration of local pointer 'second' before ${assignment.nodeId()}".toString() +
                ", initialized by it"
        translated.provenance()[1].location() == translated.provenance()[2].location()

        where:
        description        | initializer          | rhs
        "the entry pointer" | ref(HEAD)            | "head"
        "a pointer field"   | field(HEAD, "next")  | "head.next"
    }

    def "a declaration initialized by #description starts NULL and a later assignment replaces it"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def initialization = pointerAssignment("init", 10, SECOND, initializer, [], [],
            true, true)
        def assignment = pointerAssignment("assign", 11, SECOND, ref(HEAD), [HEAD], [])
        def target = target("target", 12, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])

        when:
        def translated = translate([guard, initialization, assignment, target])

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", new PointerValue.NullPtr()),
            new PathOperation.Assign("second", "NULL"),
            new PathOperation.Assign("second", "head"),
            new PathOperation.Deref("second.value")
        ]
        translated.provenance()[1].explanation().endsWith(", initialized with NULL by it")

        where:
        description               | initializer
        "an explicit NULL"         | new CpgExpression.NullLiteral()
        "the integer zero literal" | new CpgExpression.IntegerLiteral(0)
    }

    def "a declaration is uninitialized wherever the following assignment is written, unless an initializer exists"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def assignment = pointerAssignment("assign", 10, SECOND, field(HEAD, "next"), [HEAD], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])

        when:
        def translated = translate([guard, assignment, target], declarations)

        then:
        translated.document().operations()[1] == new PathOperation.Declare("second", initial)

        where:
        declarations                                                    | initial
        [(SECOND.id()): declared(9)]                                    | UNINITIALIZED
        [(SECOND.id()): declared(10)]                                   | UNINITIALIZED
        [(SECOND.id()): declared(9, true)]                              | new PointerValue.UnknownPtr()
    }

    def "two initializers on one line are each recognized by the position of their own destination"() {
        given:
        def first = pointerAssignment("first", 10, SECOND, field(HEAD, "next"), [HEAD], [],
            true, true)
        def second = pointerAssignment("second", 10, THIRD, ref(SECOND), [SECOND],
            [first.nodeId()], true, true)
        def target = target("target", 11, field(THIRD, "value"), [THIRD],
            [second.nodeId()], [])

        when:
        def translated = translate([first, second, target])

        then:
        translated.document().operations() == [
            new PathOperation.Declare("second", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Declare("third", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("third", "second"),
            new PathOperation.Deref("third.value")
        ]
    }

    def "a NULL initializer read before any assignment is undetermined because static storage is invisible"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def initialization = pointerAssignment("init", 10, SECOND,
            new CpgExpression.NullLiteral(), [], [], true, true)
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [initialization.nodeId()], [guard.nodeId()])

        when:
        translate([guard, initialization, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        error.nodeId() == target.nodeId()
        error.message.contains("initialized with NULL at its declaration and read before any assignment")
        error.message.contains("static storage")
    }

    def "a declaration #condition is an undetermined declaration state"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def assignment = pointerAssignment("assign", 10, SECOND, field(HEAD, "next"), [HEAD], [],
            located)
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])

        when:
        translate([guard, assignment, target], declarations)

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        error.message.contains(fragment)

        where:
        condition                               | located | declarations              | fragment
        "that is not in the slice"              | true    | [:]                       | "declaration of pointer 'second' is not in the slice"
        "whose assignment has no position"      | false   | [(SECOND.id()): declared(9)] | "does not locate the assignment to pointer 'second'"
    }

    def "a local pointer #condition on the path is reported as #reason"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def read = predicate("read", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(SECOND), new CpgExpression.NullLiteral()), TRUE, [SECOND])
        def target = target("target", 11, field(HEAD, "value"), [HEAD],
            [], [guard.nodeId(), read.nodeId()])

        when:
        translate([guard, read, target], declarations)

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.valueOf(reason)
        error.message.contains(fragment)

        where:
        condition                                    | declarations             | reason                       | fragment
        "declared in the slice but never assigned"   | [(SECOND.id()): declared(9)] | "UNDETERMINED_DECLARATION_STATE" | "is read without any assignment on the path"
        "not a declared local and never assigned"    | [:]                      | "UNRESOLVED_ALIAS"            | "path references additional undefined pointer symbol"
    }

    def "an automatic local pointer without initializer and without address-of operator is declared uninitialized before #use"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def read = predicate("read", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(SECOND), new CpgExpression.NullLiteral()), TRUE, [SECOND])
        def assignment = pointerAssignment("assign", 11, SECOND, ref(HEAD), [HEAD], [])
        def afterAssignment = target("target", 12, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId(), read.nodeId()])
        def onlyUse = target("target", 11, field(SECOND, "value"), [SECOND], [], [guard.nodeId()])
        def declarations = [(SECOND.id()): new ExtractedCpgPath.Declaration(
                declared(9).location(), false, ExtractedCpgPath.Declaration.Storage.AUTOMATIC, false)]

        when:
        def translated = translate(usesBeforeAssignment ? [guard, read, assignment, afterAssignment] : [guard, onlyUse],
                declarations)
        def mapping = new AddressMapper("head", "inspect", structure())
                .processPath(translated.document().operations())

        then:
        translated.document().operations() == operations
        translated.provenance()*.phase() == phases
        translated.provenance()[1].cpgNodeIds() == [SECOND.declarationId(), "node:" + useNode]
        translated.provenance()[1].explanation() == expected
        mapping.status() == ResultStatus.VIOLATION
        mapping.violationKind() == heapmapper.model.ViolationKind.UNINITIALIZED_POINTER_USE
        mapping.terminalOperationIndex() == 2
        mapping.variables()["second"] == UNINITIALIZED
        mapping.inputStructure().keySet() == [1] as Set

        where:
        use                                     | usesBeforeAssignment | useNode  | expected | operations                                                                                                                                                        | phases
        "its only use, the target"              | false                 | "target" | "declaration of local pointer 'second' before node:target, uninitialized at its declaration: automatic storage, no initializer, no address-of operator for it in the translation unit" | [new PathOperation.Constraint("head != NULL"), new PathOperation.Declare("second", UNINITIALIZED), new PathOperation.Deref("second.value")]                                                      | [OperationPhase.INITIAL_STATE_CONSTRAINT, OperationPhase.RUNTIME_PATH_OPERATION, OperationPhase.TARGET_OPERATION]
        "a comparison that precedes its assignment" | true               | "read"   | "declaration of local pointer 'second' before node:read, uninitialized at its declaration: automatic storage, no initializer, no address-of operator for it in the translation unit" | [new PathOperation.Constraint("head != NULL"), new PathOperation.Declare("second", UNINITIALIZED), new PathOperation.Constraint("second == NULL"), new PathOperation.Assign("second", "head"), new PathOperation.Deref("second.value")] | [OperationPhase.INITIAL_STATE_CONSTRAINT, OperationPhase.RUNTIME_PATH_OPERATION, OperationPhase.RUNTIME_PATH_OPERATION, OperationPhase.RUNTIME_PATH_OPERATION, OperationPhase.TARGET_OPERATION]
    }

    def "a local pointer read without an assignment stays undetermined when #condition"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def target = target("target", 11, field(SECOND, "value"), [SECOND], [], [guard.nodeId()])
        def declarations = [(SECOND.id()): new ExtractedCpgPath.Declaration(
                declared(9).location(), initialized, ExtractedCpgPath.Declaration.Storage.valueOf(storage), addressTaken)]

        when:
        translate([guard, target], declarations)

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        error.getMessage().contains(fragment)
        error.getMessage().contains("pointer 'second'")

        where:
        condition                                 | storage     | initialized | addressTaken | fragment
        "its address is taken in the function"     | "AUTOMATIC" | false       | true          | "is read without any assignment on the path and its address is taken"
        "it has an initializer the slice does not" | "AUTOMATIC" | true        | false         | "the slice does not show whether it is initialized"
        "the storage class is unknown"             | "UNKNOWN"   | false       | false         | "the slice does not show whether it is initialized"
        "the address fact is unknown"              | "UNKNOWN"   | false       | true          | "the slice does not show whether it is initialized"
        "it is static"                             | "STATIC"    | false       | false         | "is a static local and is read without any assignment on the path"
    }

    def "only an automatic declaration without initializer and without address-of operator proves an uninitialized start"() {
        expect:
        new ExtractedCpgPath.Declaration(declared(9).location(), false, ExtractedCpgPath.Declaration.Storage.AUTOMATIC, false).startsUninitialized()
        !new ExtractedCpgPath.Declaration(declared(9).location(), true, ExtractedCpgPath.Declaration.Storage.AUTOMATIC, false).startsUninitialized()
        !new ExtractedCpgPath.Declaration(declared(9).location(), false, ExtractedCpgPath.Declaration.Storage.AUTOMATIC, true).startsUninitialized()
        !new ExtractedCpgPath.Declaration(declared(9).location(), false, ExtractedCpgPath.Declaration.Storage.STATIC, false).startsUninitialized()
        !new ExtractedCpgPath.Declaration(declared(9).location(), false, ExtractedCpgPath.Declaration.Storage.UNKNOWN, false).startsUninitialized()

        and: "the shorter constructors keep the conservative value of the address fact"
        new ExtractedCpgPath.Declaration(declared(9).location(), false).addressTaken()
        new ExtractedCpgPath.Declaration(declared(9).location(), false, ExtractedCpgPath.Declaration.Storage.AUTOMATIC).addressTaken()
    }

    def "a NULL initializer read at once is #outcome for #storage storage"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def initialization = pointerAssignment("init", 10, SECOND, new CpgExpression.NullLiteral(),
            [], [], true, true)
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [initialization.nodeId()], [guard.nodeId()])
        def declarations = [(SECOND.id()): new ExtractedCpgPath.Declaration(
                declared(9).location(), true, ExtractedCpgPath.Declaration.Storage.valueOf(storage))]

        when:
        def translated = translate([guard, initialization, target], declarations)

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", new PointerValue.NullPtr()),
            new PathOperation.Assign("second", "NULL"),
            new PathOperation.Deref("second.value")
        ]

        where:
        storage     | outcome
        "AUTOMATIC" | "generated"
    }

    def "a NULL initializer read at once is undetermined for #storage storage because #reason"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def initialization = pointerAssignment("init", 10, SECOND, new CpgExpression.NullLiteral(),
            [], [], true, true)
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [initialization.nodeId()], [guard.nodeId()])
        def declarations = [(SECOND.id()): new ExtractedCpgPath.Declaration(
                declared(9).location(), true, ExtractedCpgPath.Declaration.Storage.valueOf(storage))]

        when:
        translate([guard, initialization, target], declarations)

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        error.getMessage().contains(fragment)

        where:
        storage   | reason                                                    | fragment
        "STATIC"  | "its value may come from an earlier call"                  | "is a static local and is read before a statement assignment"
        "UNKNOWN" | "the slice does not show whether the storage is static"  | "the slice does not show whether it has static storage"
    }

    def "a static local pointer is declared unknown and is generated when an assignment precedes the read"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def initialization = pointerAssignment("init", 10, SECOND, new CpgExpression.NullLiteral(),
            [], [], true, true)
        def assignment = pointerAssignment("assign", 11, SECOND, ref(HEAD), [HEAD], [])
        def read = target("target", 12, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])
        def staticDeclaration = [(SECOND.id()): new ExtractedCpgPath.Declaration(
                declared(9).location(), true, ExtractedCpgPath.Declaration.Storage.STATIC)]

        when:
        def translated = translate([guard, initialization, assignment, read], staticDeclaration)

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("second", "NULL"),
            new PathOperation.Assign("second", "head"),
            new PathOperation.Deref("second.value")
        ]

        when:
        def statement = pointerAssignment("assign", 10, SECOND, ref(HEAD), [HEAD], [])
        def plain = translate([guard, statement,
                target("later", 11, field(SECOND, "value"), [SECOND], [statement.nodeId()], [guard.nodeId()])],
                [(SECOND.id()): new ExtractedCpgPath.Declaration(declared(9).location(), false,
                        ExtractedCpgPath.Declaration.Storage.STATIC)])

        then:
        plain.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("second", "head"),
            new PathOperation.Deref("second.value")
        ]
        plain.provenance()[1].explanation() ==
            "declaration of local pointer 'second' before ${statement.nodeId()}"
    }

    def "a local pointer with #storage storage read without any assignment is refused with #fragment"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def read = predicate("read", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(SECOND), new CpgExpression.NullLiteral()), TRUE, [SECOND])
        def target = target("target", 11, field(HEAD, "value"), [HEAD],
            [], [guard.nodeId(), read.nodeId()])
        def declarations = [(SECOND.id()): new ExtractedCpgPath.Declaration(
                declared(9).location(), false, storage)]

        when:
        translate([guard, read, target], declarations)

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        error.getMessage().contains(fragment)

        where:
        storage                                               | fragment
        ExtractedCpgPath.Declaration.Storage.STATIC            | "is a static local and is read without any assignment"
        ExtractedCpgPath.Declaration.Storage.UNKNOWN           | "is read without any assignment on the path; the slice does not show whether it is initialized"
    }

    def "rejects a use that depends on an obsolete definition"() {
        given:
        def first = pointerAssignment("first", 10, SECOND, ref(HEAD), [HEAD], [])
        def second = pointerAssignment("second", 11, SECOND, field(HEAD, "next"),
            [HEAD], [])
        def target = target("target", 12, field(SECOND, "value"), [SECOND],
            [first.nodeId()], [])

        when:
        translate([first, second, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
        error.message.contains("missing data dependency for symbol ${SECOND.id()}")
    }

    def "rejects a local pointer used before its first definition"() {
        given:
        def use = predicate("use", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(SECOND), new CpgExpression.NullLiteral()), TRUE, [SECOND])
        def definition = pointerAssignment("assign", 11, SECOND, field(HEAD, "next"),
            [HEAD], [])
        def target = target("target", 12, field(HEAD, "value"), [HEAD], [], [use.nodeId()])

        when:
        translate([use, definition, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        error.nodeId() == use.nodeId()
        error.message.contains("used before its first definition")
    }

    def "rejects a local pointer read by its own first definition"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def selfAssignment = pointerAssignment("self", 10, SECOND, field(SECOND, "next"),
            [SECOND], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [selfAssignment.nodeId()], [guard.nodeId()])

        when:
        translate([guard, selfAssignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNDETERMINED_DECLARATION_STATE
        error.nodeId() == selfAssignment.nodeId()
    }

    @Unroll
    def "translates #source assigned to a local pointer as #expected"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def assignment = pointerAssignment("assign", 10, SECOND, source, [], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])

        when:
        def translated = translate([guard, assignment, target])

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", expected),
            new PathOperation.Deref("second.value")
        ]

        where:
        source                              | expected
        new CpgExpression.NullLiteral()     | "NULL"
        new CpgExpression.IntegerLiteral(0) | "NULL"
    }

    def "rejects a non-zero integer literal assigned to a pointer"() {
        given:
        def guard = predicate("guard", 9,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def assignment = pointerAssignment("assign", 10, SECOND,
            new CpgExpression.IntegerLiteral(1), [], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])

        when:
        translate([guard, assignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_POINTER_OPERATION
        error.message.contains("integer literal 1 cannot be used as a pointer")
    }

    @Unroll
    def "normalizes a comparison of #description with integer zero to #expected"() {
        given:
        def guard = predicate("guard", 10,
            binary(operator, term, new CpgExpression.IntegerLiteral(0)), polarity, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        def translated = translate([guard, target])

        then:
        translated.document().operations()[0] == new PathOperation.Constraint(expected)

        where:
        description         | term                 | operator                                | polarity | expected
        "the entry pointer" | ref(HEAD)            | CpgExpression.BinaryOperator.EQUALS     | TRUE     | "head == NULL"
        "the entry pointer" | ref(HEAD)            | CpgExpression.BinaryOperator.NOT_EQUALS | FALSE    | "head == NULL"
        "the entry pointer" | ref(HEAD)            | CpgExpression.BinaryOperator.NOT_EQUALS | TRUE     | "head != NULL"
        "a pointer field"   | field(HEAD, "next")  | CpgExpression.BinaryOperator.EQUALS     | FALSE    | "head.next != NULL"
        "an integer field"  | field(HEAD, "value") | CpgExpression.BinaryOperator.EQUALS     | TRUE     | "head.value == 0"
        "an integer field"  | field(HEAD, "value") | CpgExpression.BinaryOperator.NOT_EQUALS | FALSE    | "head.value == 0"
    }

    def "normalizes integer zero on the left side of a pointer comparison"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                new CpgExpression.IntegerLiteral(0), ref(HEAD)), TRUE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        def translated = translate([guard, target])

        then:
        translated.document().operations()[0] == new PathOperation.Constraint("NULL != head")
    }

    def "rejects a comparison of a pointer with a non-zero integer literal"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(HEAD), new CpgExpression.IntegerLiteral(1)), TRUE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        translate([guard, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_POINTER_OPERATION
    }

    def "marks a predicate on a target-local alias as runtime"() {
        given:
        def assignment = pointerAssignment("assign", 10, SECOND, field(HEAD, "next"), [HEAD], [])
        def guard = predicate("guard", 11,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(SECOND), new CpgExpression.NullLiteral()), TRUE, [SECOND])
        guard = new CpgPathElement(
            guard.nodeId(), guard.kind(), guard.category(), guard.expression(), guard.call(),
            guard.definitions(), guard.uses(), guard.fieldAccesses(), guard.branchPolarity(),
            [assignment.nodeId()], guard.controllingPredicateIds(), guard.provenance())
        def target = target("target", 12, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])

        when:
        def translated = translate([assignment, guard, target])

        then:
        translated.document().operations()[2] == new PathOperation.Constraint("second != NULL")
        translated.provenance()[2].phase() == OperationPhase.RUNTIME_PATH_OPERATION
    }

    def "translates a standalone one-level field read as dereference"() {
        given:
        def read = fieldRead("read", 10, field(HEAD, "next"), [HEAD], [])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        expect:
        translate([read, target]).document().operations() == [
            new PathOperation.Deref("head.next"),
            new PathOperation.Deref("head.value")
        ]
    }

    def "translates a pointer field store as a runtime assignment"() {
        given:
        def alias = pointerAssignment("alias", 10, SECOND, ref(HEAD), [HEAD], [])
        def store = fieldWrite("store", 11, field(HEAD, "next"), ref(SECOND),
            [HEAD, SECOND], [alias.nodeId()])
        def target = target("target", 12, field(HEAD, "next"), [HEAD], [store.nodeId()], [])

        when:
        def translated = translate([alias, store, target])

        then:
        translated.document().operations() == [
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "head"),
            new PathOperation.Assign("head.next", "second"),
            new PathOperation.Deref("head.next")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance()[2].explanation() == "runtime CPG assignment ${store.nodeId()}"
    }

    @Unroll
    def "translates a pointer field store of #kind as #expected"() {
        given:
        def store = fieldWrite("store", 10, field(HEAD, "next"), source, [HEAD], [])
        def target = target("target", 11, field(HEAD, "next"), [HEAD], [store.nodeId()], [])

        when:
        def translated = translate([store, target])

        then:
        translated.document().operations() == [
            new PathOperation.Assign("head.next", expected),
            new PathOperation.Deref("head.next")
        ]

        where:
        kind   | source                              | expected
        "NULL" | new CpgExpression.NullLiteral()     | "NULL"
        "zero" | new CpgExpression.IntegerLiteral(0) | "NULL"
    }

    def "translates a pointer field store from another field"() {
        given:
        def alias = pointerAssignment("alias", 10, SECOND, ref(HEAD), [HEAD], [])
        def store = fieldWrite("store", 11, field(HEAD, "next"), field(SECOND, "next"),
            [HEAD, SECOND], [alias.nodeId()])
        def target = target("target", 12, field(HEAD, "next"), [HEAD], [store.nodeId()], [])

        when:
        def translated = translate([alias, store, target])

        then:
        translated.document().operations()[-2..-1] == [
            new PathOperation.Assign("head.next", "second.next"),
            new PathOperation.Deref("head.next")
        ]
    }

    def "translates a scalar field store as a runtime assignment, not as a constraint"() {
        given:
        def store = fieldWrite("store", 10, field(HEAD, "value"),
            new CpgExpression.IntegerLiteral(7), [HEAD], [])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [store.nodeId()], [])

        when:
        def translated = translate([store, target])

        then:
        translated.document().operations() == [
            new PathOperation.Assign("head.value", "7"),
            new PathOperation.Deref("head.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
    }

    def "translates a scalar field copy from another field"() {
        given:
        def alias = pointerAssignment("alias", 10, SECOND, ref(HEAD), [HEAD], [])
        def store = fieldWrite("store", 11, field(HEAD, "value"), field(SECOND, "value"),
            [HEAD, SECOND], [alias.nodeId()])
        def target = target("target", 12, field(HEAD, "value"), [HEAD], [store.nodeId()], [])

        when:
        def translated = translate([alias, store, target])

        then:
        translated.document().operations()[-2..-1] == [
            new PathOperation.Assign("head.value", "second.value"),
            new PathOperation.Deref("head.value")
        ]
    }

    def "rejects a scalar field store from #description"() {
        given:
        def alias = pointerAssignment("alias", 10, SECOND, ref(HEAD), [HEAD], [])
        def store = fieldWrite("store", 11, field(HEAD, "value"), source, uses, [alias.nodeId()])
        def target = target("target", 12, field(HEAD, "value"), [HEAD], [store.nodeId()], [])

        when:
        translate([alias, store, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_EXPRESSION

        where:
        description        | source                  | uses
        "a pointer field"  | field(SECOND, "next")   | [HEAD, SECOND]
        "a pointer symbol" | ref(SECOND)             | [HEAD, SECOND]
    }

    def "rejects a pointer field store from a non-zero integer literal"() {
        given:
        def store = fieldWrite("store", 10, field(HEAD, "next"),
            new CpgExpression.IntegerLiteral(1), [HEAD], [])
        def target = target("target", 11, field(HEAD, "next"), [HEAD], [store.nodeId()], [])

        when:
        translate([store, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_POINTER_OPERATION
    }

    def "rejects scalar assignment"() {
        given:
        def scalar = new CpgNode.Symbol("symbol:n", "node:n", "n", "builtin:int", 0)
        def assignment = element("scalar", CpgPathElement.Kind.SCALAR_ASSIGNMENT,
            CpgPathElement.Category.RUNTIME_EVENT, 10,
            binary(CpgExpression.BinaryOperator.ASSIGN,
                ref(scalar), new CpgExpression.IntegerLiteral(7)), null,
            [scalar], [], [], UNCONDITIONAL, [], [])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        translate([assignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_RUNTIME_SEMANTICS
    }

    def "rejects missing reaching definition dependency"() {
        given:
        def assignment = pointerAssignment("assign", 10, SECOND, field(HEAD, "next"), [HEAD], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND], [], [])

        when:
        translate([assignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
    }

    def "rejects shadowed symbols that collapse to one backend name"() {
        given:
        def shadow = new CpgNode.Symbol("symbol:shadow", "node:shadow", "head", TYPE, 1)
        def assignment = pointerAssignment("assign", 10, shadow, ref(HEAD), [HEAD], [])
        def target = target("target", 11, field(shadow, "value"), [shadow],
            [assignment.nodeId()], [])

        when:
        translate([assignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNRESOLVED_ALIAS
    }

    def "rejects multiple symbol identities for one declaration"() {
        given:
        def duplicate = new CpgNode.Symbol(
            "symbol:duplicate", HEAD.declarationId(), "duplicate", TYPE, 1)
        def assignment = pointerAssignment("assign", 10, duplicate, ref(HEAD), [HEAD], [])
        def target = target("target", 11, field(duplicate, "value"), [duplicate],
            [assignment.nodeId()], [])

        when:
        translate([assignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
    }

    def "rejects backend reserved NULL as a symbol name"() {
        given:
        def reserved = new CpgNode.Symbol(
            "symbol:reserved", "node:reserved", "NULL", TYPE, 1)
        def assignment = pointerAssignment("assign", 10, reserved, ref(HEAD), [HEAD], [])
        def target = target("target", 11, field(reserved, "value"), [reserved],
            [assignment.nodeId()], [])

        when:
        translate([assignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNRESOLVED_SYMBOL
    }

    def "rejects a path that does not reference the declared entry pointer"() {
        given:
        def target = target("target", 10, field(SECOND, "value"), [SECOND], [], [])

        when:
        translate([target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNRESOLVED_SYMBOL
    }

    def "rejects a pointer whose semantic type differs from the entry pointer"() {
        given:
        def other = new CpgNode.Symbol(
            "symbol:other", "node:other", "other", "type:Other", 1)
        def assignment = pointerAssignment("assign", 10, other, ref(HEAD), [HEAD], [])
        def target = target("target", 11,
            new CpgExpression.FieldRef(other.id(), "value", "type:Other", "builtin:int"),
            [other], [assignment.nodeId()], [])

        when:
        translate([assignment, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_POINTER_OPERATION
    }

    def "rejects an authoritative dependency with the wrong symbol identity"() {
        given:
        def assignment = pointerAssignment("assign", 10, SECOND, ref(HEAD), [HEAD], [])
        def target = target("target", 11, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [])
        def source = path([assignment, target])
        source = new ExtractedCpgPath(
            source.target(), source.targetNode(), source.elements(),
            [new ExtractedCpgPath.DataDependency(
                assignment.nodeId(), target.nodeId(), HEAD.id())],
            source.controlDependencies())

        when:
        new CpgToPathTranslator().translate(source, structure(), HEAD.id())

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
    }

    def "rejects expression symbols omitted from element uses"() {
        given:
        def assignment = pointerAssignment("assign", 10, SECOND, ref(HEAD), [HEAD], [])
        def validGuard = predicate("guard", 11,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(SECOND, "value"), new CpgExpression.IntegerLiteral(7)), TRUE, [SECOND])
        def guard = new CpgPathElement(
            validGuard.nodeId(), validGuard.kind(), validGuard.category(),
            validGuard.expression(), validGuard.call(), validGuard.definitions(), [HEAD],
            validGuard.fieldAccesses(), validGuard.branchPolarity(), [],
            validGuard.controllingPredicateIds(), validGuard.provenance())
        def target = target("target", 12, field(SECOND, "value"), [SECOND],
            [assignment.nodeId()], [guard.nodeId()])
        def source = new ExtractedCpgPath(
            new TargetPoint("inspect", target.provenance().location()), target,
            [assignment, guard, target],
            [new ExtractedCpgPath.DataDependency(
                assignment.nodeId(), target.nodeId(), SECOND.id())],
            [new ExtractedCpgPath.ControlDependency(
                guard.nodeId(), target.nodeId(), guard.branchPolarity())])

        when:
        new CpgToPathTranslator().translate(source, structure(), HEAD.id())

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
    }

    def "rejects invented controllers absent from authoritative control edges"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])
        def source = new ExtractedCpgPath(
            new TargetPoint("inspect", target.provenance().location()), target,
            [guard, target], [], [])

        when:
        new CpgToPathTranslator().translate(source, structure(), HEAD.id())

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
    }

    def "rejects unsupported field identity"() {
        given:
        def target = target("target", 10, field(HEAD, "missing"), [HEAD], [], [])

        when:
        translate([target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_FIELD_ACCESS
    }

    def "rejects malloc without structured allocation size semantics"() {
        given:
        def allocation = allocation("alloc", 10, "malloc", SECOND)
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        translate([allocation, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_MEMORY_OPERATION
    }

    def "rejects calloc because zero initialization would be lost"() {
        given:
        def allocation = allocation("alloc", 10, "calloc", SECOND)
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        translate([allocation, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_MEMORY_OPERATION
    }

    def "keeps free as runtime and target dereference as target operation"() {
        given:
        def free = deallocation("free", 10, HEAD)
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        def translated = translate([free, target])

        then:
        translated.document().operations() == [
            new PathOperation.Free("head"),
            new PathOperation.Deref("head.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
        translated.document().operations().findAll { operation ->
            operation instanceof PathOperation.Constraint
        }.isEmpty()
    }

    def "translates standard free as the target operation after one object use"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def read = fieldRead("read", 11, field(HEAD, "value"), [HEAD], [])
        def target = targetFree("target", 12, HEAD, [], [guard.nodeId()])

        when:
        def translated = translate([guard, read, target])
        def mapping = new AddressMapper("head", "inspect", structure())
            .processPath(translated.document().operations())

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Deref("head.value"),
            new PathOperation.Free("head")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance().last().explanation() == "selected CPG target node:target"
        mapping.status() == ResultStatus.SAFE
        mapping.nodeStates()[mapping.env()["head"]] == "freed"
    }

    def "translates one target free through a pointer alias"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), TRUE, [HEAD])
        def alias = pointerAssignment("alias", 11, SECOND, ref(HEAD), [HEAD], [])
        def read = fieldRead("read", 12, field(SECOND, "value"), [SECOND], [alias.nodeId()])
        def target = targetFree("target", 13, SECOND, [alias.nodeId()], [guard.nodeId()])

        when:
        def translated = translate([guard, alias, read, target])
        def mapping = new AddressMapper("head", "inspect", structure())
            .processPath(translated.document().operations())

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", UNINITIALIZED),
            new PathOperation.Assign("second", "head"),
            new PathOperation.Deref("second.value"),
            new PathOperation.Free("second")
        ]
        translated.provenance().count {
            it.phase() == OperationPhase.TARGET_OPERATION
        } == 1
        mapping.status() == ResultStatus.SAFE
        mapping.env()["head"] == mapping.env()["second"]
        mapping.nodeStates()[mapping.env()["second"]] == "freed"
    }

    def "rejects an ordinary call used as a target"() {
        given:
        def target = element("target", CpgPathElement.Kind.TARGET,
            CpgPathElement.Category.TARGET_OPERATION, 10, null,
            new CpgNode.Call("observe", "observe", CpgNode.CallKind.NORMAL, [HEAD.id()]),
            [], [HEAD], [], UNCONDITIONAL, [], [])

        when:
        translate([target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_EXPRESSION
    }

    def "marks a predicate after free as runtime even for the entry pointer"() {
        given:
        def free = deallocation("free", 10, HEAD)
        def guard = predicate("guard", 11,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(HEAD, "value"), new CpgExpression.IntegerLiteral(7)), TRUE, [HEAD])
        def target = target("target", 12, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])

        when:
        def translated = translate([free, guard, target])

        then:
        translated.provenance()[1].phase() == OperationPhase.RUNTIME_PATH_OPERATION
    }

    def "rejects deallocation with an additional hidden expression"() {
        given:
        def validFree = deallocation("free", 10, HEAD)
        def expression = field(HEAD, "value")
        def malformedFree = new CpgPathElement(
            validFree.nodeId(), validFree.kind(), validFree.category(), expression,
            validFree.call(), validFree.definitions(), validFree.uses(),
            fieldAccesses(expression, CpgNode.AccessKind.READ), validFree.branchPolarity(),
            validFree.dataDependencyIds(), validFree.controllingPredicateIds(),
            validFree.provenance())
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        translate([malformedFree, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
    }

    def "rejects unknown memory call semantics"() {
        given:
        def badCall = new CpgNode.Call("arena_alloc", "arena_alloc",
            CpgNode.CallKind.OTHER, [])
        def allocation = element("alloc", CpgPathElement.Kind.ALLOCATION,
            CpgPathElement.Category.RUNTIME_EVENT, 10, null, badCall,
            [occurrence(SECOND, new SourceLocation(FILE, 10, 1))], [], [],
            UNCONDITIONAL, [], [])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        translate([allocation, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_MEMORY_OPERATION
    }

    def "rejects ordinary call without dropping it"() {
        given:
        def call = element("call", CpgPathElement.Kind.CALL,
            CpgPathElement.Category.RUNTIME_EVENT, 10, null,
            new CpgNode.Call("observe", "observe", CpgNode.CallKind.NORMAL, []),
            [], [], [], UNCONDITIONAL, [], [])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        translate([call, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.UNSUPPORTED_EXPRESSION
    }

    def "rejects predicate that does not control target"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), FALSE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [])

        when:
        translate([guard, target])

        then:
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == Reason.INCONSISTENT_PATH_DATA
    }

    def "translation is deterministic and preserves operation provenance order"() {
        given:
        def guard = predicate("guard", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), FALSE, [HEAD])
        def target = target("target", 11, field(HEAD, "value"), [HEAD], [], [guard.nodeId()])
        def source = path([guard, target])
        def translator = new CpgToPathTranslator()

        when:
        def first = translator.translate(source, structure(), HEAD.id())
        def second = translator.translate(source, structure(), HEAD.id())

        then:
        first == second
        first.provenance()*.operationIndex() == [0, 1]
        first.provenance()*.location()*.line() == [10, 11]
        first.provenance()*.cpgNodeIds() == [[guard.nodeId()], [target.nodeId()]]
    }

    def "translated supported path is semantically accepted by AddressMapper"() {
        given:
        def first = predicate("headGuard", 10,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(HEAD), new CpgExpression.NullLiteral()), FALSE, [HEAD])
        def second = predicate("nextGuard", 11,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(HEAD, "next"), new CpgExpression.NullLiteral()), FALSE, [HEAD])
        def value = predicate("valueGuard", 12,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                field(HEAD, "value"), new CpgExpression.IntegerLiteral(7)), FALSE, [HEAD])
        def controllers = [first.nodeId(), second.nodeId(), value.nodeId()]
        def target = target("target", 13, field(HEAD, "value"), [HEAD], [], controllers)

        when:
        def translated = translate([first, second, value, target])
        def mapping = new AddressMapper("head", "inspect_guarded", structure())
            .processPath(translated.document().operations())

        then:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Constraint("head.next != NULL"),
            new PathOperation.Constraint("head.value == 7"),
            new PathOperation.Deref("head.value")
        ]
        mapping.status() == ResultStatus.SAFE
        mapping.env()["head"] != null
        mapping.numericValues().values()*.values().flatten() == [7]
    }

    private static ExtractedPath translate(
            List<CpgPathElement> elements,
            Map<String, ExtractedCpgPath.Declaration> declarations = null) {
        new CpgToPathTranslator().translate(path(elements, declarations), structure(), HEAD.id())
    }

    private static ExtractedCpgPath path(
            List<CpgPathElement> elements,
            Map<String, ExtractedCpgPath.Declaration> declarations = null) {
        def target = elements.last()
        def point = new TargetPoint("inspect", target.provenance().location())
        def byId = elements.collectEntries { [(it.nodeId()): it] }
        def data = elements.collectMany { consumer ->
            consumer.dataDependencyIds().collect { producerId ->
                def producer = byId[producerId] as CpgPathElement
                def symbolIds = producer.definitions()*.id().intersect(consumer.uses()*.id())
                if (symbolIds.isEmpty()) {
                    def writtenBases = producer.fieldAccesses().findAll {
                        it.access() == CpgNode.AccessKind.WRITE
                    }*.baseSymbolId()
                    def consumedBases = consumer.fieldAccesses()*.baseSymbolId()
                    symbolIds = writtenBases.intersect(consumedBases)
                }
                assert symbolIds.size() == 1
                new ExtractedCpgPath.DataDependency(
                    producerId, consumer.nodeId(), symbolIds.first())
            }
        }
        def control = elements.collectMany { controlled ->
            controlled.controllingPredicateIds().collect { predicateId ->
                def predicate = byId[predicateId] as CpgPathElement
                new ExtractedCpgPath.ControlDependency(
                    predicateId, controlled.nodeId(), predicate.branchPolarity())
            }
        }
        new ExtractedCpgPath(point, target, elements, data, control,
                declarations == null ? declarationOnAnEarlierLine(elements) : declarations)
    }

    private static Map<String, ExtractedCpgPath.Declaration> declarationOnAnEarlierLine(
            List<CpgPathElement> elements) {
        def declarations = [:]
        elements.collectMany { it.definitions() }.unique().findAll {
            it.pointerDepth() > 0 && it.id() != HEAD.id()
        }.each { symbol ->
            def first = elements.find { it.definitions().contains(symbol) }
            declarations[symbol.id()] = declared(first.provenance().location().line() - 1)
        }
        declarations
    }

    private static ExtractedCpgPath.Declaration declared(int line, boolean initialized = false) {
        new ExtractedCpgPath.Declaration(new SourceLocation(FILE, Math.max(1, line), 1), initialized)
    }

    private static CpgNode.Symbol occurrence(CpgNode.Symbol symbol, SourceLocation location) {
        new CpgNode.Symbol(symbol.id(), symbol.declarationId(), symbol.name(), symbol.typeId(),
                symbol.pointerDepth(), location)
    }

    private static StructureModel structure() {
        new StructureModel("Cell", [
            FieldModel.intField("value"),
            FieldModel.pointerField("next", "Cell")
        ])
    }

    private static CpgPathElement predicate(
        String id,
        int line,
        CpgExpression expression,
        CpgPathElement.BranchPolarity polarity,
        List<CpgNode.Symbol> uses
    ) {
        element(id, CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Category.PATH_CONDITION, line, expression, null,
            [], uses, fieldAccesses(expression, CpgNode.AccessKind.READ),
            polarity, [], [])
    }

    private static CpgPathElement pointerAssignment(
        String id,
        int line,
        CpgNode.Symbol destination,
        CpgExpression source,
        List<CpgNode.Symbol> uses,
        List<String> dependencies,
        boolean located = true,
        boolean initializer = false
    ) {
        def position = located ? new SourceLocation(FILE, line, initializer ? 2 : 1) : null
        element(id, CpgPathElement.Kind.POINTER_ASSIGNMENT,
            CpgPathElement.Category.RUNTIME_EVENT, line,
            binary(CpgExpression.BinaryOperator.ASSIGN, ref(destination), source), null,
            [occurrence(destination, position)], uses, fieldAccesses(source, CpgNode.AccessKind.READ),
            UNCONDITIONAL, dependencies, [])
    }

    private static CpgPathElement fieldRead(
        String id,
        int line,
        CpgExpression.FieldRef field,
        List<CpgNode.Symbol> uses,
        List<String> dependencies
    ) {
        element(id, CpgPathElement.Kind.FIELD_READ,
            CpgPathElement.Category.RUNTIME_EVENT, line, field, null,
            [], uses, fieldAccesses(field, CpgNode.AccessKind.READ),
            UNCONDITIONAL, dependencies, [])
    }

    private static CpgPathElement fieldWrite(
        String id,
        int line,
        CpgExpression.FieldRef field,
        CpgExpression source,
        List<CpgNode.Symbol> uses,
        List<String> dependencies
    ) {
        element(id, CpgPathElement.Kind.FIELD_WRITE,
            CpgPathElement.Category.RUNTIME_EVENT, line,
            binary(CpgExpression.BinaryOperator.ASSIGN, field, source), null,
            [], uses, [fieldAccess(field, CpgNode.AccessKind.WRITE)] +
                fieldAccesses(source, CpgNode.AccessKind.READ),
            UNCONDITIONAL, dependencies, [])
    }

    private static CpgPathElement allocation(
        String id,
        int line,
        String name,
        CpgNode.Symbol destination
    ) {
        element(id, CpgPathElement.Kind.ALLOCATION,
            CpgPathElement.Category.RUNTIME_EVENT, line, null,
            new CpgNode.Call(name, name, CpgNode.CallKind.MALLOC, []),
            [occurrence(destination, new SourceLocation(FILE, line, 1))], [], [],
            UNCONDITIONAL, [], [])
    }

    private static CpgPathElement deallocation(
        String id,
        int line,
        CpgNode.Symbol argument
    ) {
        element(id, CpgPathElement.Kind.DEALLOCATION,
            CpgPathElement.Category.RUNTIME_EVENT, line, null,
            new CpgNode.Call("free", "free", CpgNode.CallKind.FREE, [argument.id()]),
            [], [argument], [], UNCONDITIONAL, [], [])
    }

    private static CpgPathElement target(
        String id,
        int line,
        CpgExpression.FieldRef expression,
        List<CpgNode.Symbol> uses,
        List<String> dependencies,
        List<String> controllers
    ) {
        element(id, CpgPathElement.Kind.TARGET,
            CpgPathElement.Category.TARGET_OPERATION, line, expression, null,
            [], uses, fieldAccesses(expression, CpgNode.AccessKind.READ),
            UNCONDITIONAL, dependencies, controllers)
    }

    private static CpgPathElement targetFree(
        String id,
        int line,
        CpgNode.Symbol argument,
        List<String> dependencies,
        List<String> controllers
    ) {
        element(id, CpgPathElement.Kind.TARGET,
            CpgPathElement.Category.TARGET_OPERATION, line, null,
            new CpgNode.Call("free", "free", CpgNode.CallKind.FREE, [argument.id()]),
            [], [argument], [], UNCONDITIONAL, dependencies, controllers)
    }

    private static CpgPathElement element(
        String id,
        CpgPathElement.Kind kind,
        CpgPathElement.Category category,
        int line,
        CpgExpression expression,
        CpgNode.Call call,
        List<CpgNode.Symbol> definitions,
        List<CpgNode.Symbol> uses,
        List<CpgNode.FieldAccess> accesses,
        CpgPathElement.BranchPolarity polarity,
        List<String> dependencies,
        List<String> controllers
    ) {
        String nodeId = "node:${id}".toString()
        new CpgPathElement(
            nodeId, kind, category, expression, call, definitions, uses, accesses,
            polarity, dependencies, controllers,
            new CpgPathProvenance("inspect", new SourceLocation(FILE, line, 1),
                [nodeId], id)
        )
    }

    private static CpgNode.Symbol symbol(String name, String declaration, int pointerDepth) {
        new CpgNode.Symbol("symbol:${name}".toString(), declaration, name, TYPE, pointerDepth)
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

    private static List<CpgNode.FieldAccess> fieldAccesses(
        CpgExpression expression,
        CpgNode.AccessKind kind
    ) {
        if (expression instanceof CpgExpression.FieldRef) {
            return [fieldAccess(expression as CpgExpression.FieldRef, kind)]
        }
        if (expression instanceof CpgExpression.Binary) {
            def binary = expression as CpgExpression.Binary
            return fieldAccesses(binary.left(), kind) + fieldAccesses(binary.right(), kind)
        }
        []
    }

    private static CpgNode.FieldAccess fieldAccess(
        CpgExpression.FieldRef field,
        CpgNode.AccessKind kind
    ) {
        new CpgNode.FieldAccess(field.baseSymbolId(), field.fieldName(),
            field.ownerTypeId(), field.resultTypeId(), kind)
    }
}
