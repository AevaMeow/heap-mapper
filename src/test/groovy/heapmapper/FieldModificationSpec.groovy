package heapmapper

import heapmapper.extractor.OperationPhase
import heapmapper.mapper.AddressMapper
import heapmapper.model.FieldKey
import heapmapper.model.FieldModel
import heapmapper.model.InfeasiblePathException
import heapmapper.model.MappingResult
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.model.ViolationKind
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION

class FieldModificationSpec extends Specification {

    private static final StructureModel LINKED = new StructureModel("Linked", [
        FieldModel.intField("value"),
        FieldModel.pointerField("next", "Linked"),
        FieldModel.pointerField("prev", "Linked")
    ])

    private static final def NULL = new PointerValue.NullPtr()
    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)

    def "a runtime pointer-field store changes the current state only"() {
        when:
        def result = map([
            con("head != NULL"), asgn("head.next", "NULL"), der("head.value")],
            [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).pointerFields() == [next: NULL]
        result.inputStructure()[1].pointerFields() == [:]
        result.memory() == [1: [:]]
        result.inputStructure().keySet() == [1] as Set
    }

    def "a repeated runtime store keeps the last value"() {
        when:
        def result = map([
                con("head != NULL"), asgn("head.next", "NULL"),
                asgn("head.next", "head"), der("head.value")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).pointerFields() == [next: AT_1]
        result.inputStructure()[1].pointerFields() == [:]
    }

    def "a runtime store of #description value takes the stored object"() {
        when:
        def result = map(operations, phases)

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).pointerFields() == finalFields
        result.inputStructure()[1].pointerFields() == inputFields as Map
        result.variables() == [head: AT_1] + extraVariables

        where:
        description | operations                                                                                     | phases                                                 | finalFields          | inputFields | extraVariables
        "another variable" | [con("head != NULL"), asgn("second", "head"), asgn("head.next", "second"), der("head.value")] | [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION] | [next: AT_1] | [:] | [second: AT_1]
        "another field"   | [con("head != NULL"), con("head.prev != NULL"), asgn("head.next", "head.prev"), der("head.value")] | [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION] | [prev: AT_2, next: AT_2] | [prev: AT_2] | [:]
    }

    def "a runtime scalar store changes the current state only"() {
        when:
        def result = map([
            con("head != NULL"), asgn("head.value", "5"), der("head.value")],
            [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).scalarFields() == [value: 5]
        result.inputStructure()[1].scalarFields() == [:]
        result.values() == [:]
    }

    def "a repeated scalar store keeps the last value"() {
        when:
        def result = map([
                con("head != NULL"), asgn("head.value", "5"),
                asgn("head.value", "6"), der("head.value")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).scalarFields() == [value: 6]
        result.inputStructure()[1].scalarFields() == [:]
    }

    def "a numeric constraint after a runtime scalar store is checked against the stored value"() {
        when:
        def result = map([
                con("head != NULL"), asgn("head.value", "5"),
                con("head.value == 5"), der("head.value")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).scalarFields() == [value: 5]
        result.inputStructure()[1].scalarFields() == [:]
        result.constraints() == ["head != NULL", "head.value == 5"]
    }

    def "a numeric constraint that contradicts a runtime scalar store stays infeasible"() {
        when:
        map([
            con("head != NULL"), asgn("head.value", "5"), con("head.value == 6"), der("head.value")],
            [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        def error = thrown(InfeasiblePathException)
        error.operationIndex() == 2
        error.message.contains("conflicting numeric constraint for head.value")
    }

    def "a scalar constraint before the store stays in the input structure"() {
        when:
        def result = map([
                con("head != NULL"), con("head.value == 3"),
                asgn("head.value", "5"), der("head.value")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).scalarFields() == [value: 5]
        result.inputStructure()[1].scalarFields() == [value: 3]
        result.values() == [new FieldKey(1, "value"): 3]
    }

    def "a scalar copy takes the known value of the source field"() {
        when:
        def result = map([
                con("head != NULL"), con("head.next != NULL"), asgn("node", "head.next"),
                con("node.value == 7"), asgn("head.value", "node.value"), der("head.value")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).scalarFields() == [value: 7]
        result.inputStructure()[1].scalarFields() == [:]
        result.inputStructure()[2].scalarFields() == [value: 7]
    }

    def "a scalar copy from an unconstrained field is rejected"() {
        when:
        map([
            con("head != NULL"), asgn("head.value", "tail.value"), der("head.value")],
            [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("integer field copy requires a known source value: tail.value")
    }

    def "a store through an alias changes the object seen through the other variable"() {
        when:
        def result = map([
                con("head != NULL"), asgn("node", "head"),
                asgn("node.value", "4"), der("head.value")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).scalarFields() == [value: 4]
        result.inputStructure()[1].scalarFields() == [:]
        result.variables() == [head: AT_1, node: AT_1]
    }

    def "a modified pointer field is read through another variable"() {
        when:
        def result = map([
                con("head != NULL"), asgn("node", "head"), asgn("node.next", "head"),
                asgn("second", "head.next"), der("second.value")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).pointerFields() == [next: AT_1]
        result.inputStructure()[1].pointerFields() == [:]
        result.variables() == [head: AT_1, node: AT_1, second: AT_1]
    }

    def "a store after a read keeps the read value in the input structure"() {
        when:
        def result = map([
                con("head != NULL"), con("head.next != NULL"),
                asgn("head.next", "NULL"), der("head.value")],
                [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).pointerFields() == [next: NULL]
        result.inputStructure()[1].pointerFields() == [next: AT_2]
        result.memory() == [1: [next: 2], 2: [:]]
    }

    def "a NULL store makes a later dereference through the stored field a violation"() {
        when:
        def result = map([
                con("head != NULL"), asgn("head.next", "NULL"),
                asgn("second", "head.next"), der("second.value")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.NULL_DEREFERENCE
        result.terminalOperationIndex() == 3
        result.variables()["second"] == NULL
        result.inputStructure()[1].pointerFields() == [:]
    }

    def "a pointer constraint after a runtime store is checked against the stored value"() {
        when:
        map([
            con("head != NULL"), asgn("head.next", "NULL"), con("head.next != NULL"), der("head.value")],
            [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        def error = thrown(InfeasiblePathException)
        error.operationIndex() == 2
        error.message.contains("head.next")
    }

    def "stores without runtime phases keep the #description semantics"() {
        when:
        new AddressMapper("head", "inspect", LINKED).processPath(operations, phases)

        then:
        def error = thrown(expected)
        error.message.contains(message)

        where:
        description         | operations                                                            | phases                                     | expected                    | message
        "legacy conflict"   | [con("head != NULL"), asgn("head.next", "NULL"), asgn("head.next", "head"), der("head.value")] | null          | InfeasiblePathException     | "conflicting pointer values"
        "initial constraint"| [con("head != NULL"), asgn("head.next", "NULL"), asgn("head.next", "head"), der("head.value")] | [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT] | InfeasiblePathException | "conflicting pointer values"
        "legacy scalar"     | [con("head != NULL"), asgn("head.value", "5"), der("head.value")]             | null                                       | IllegalArgumentException    | "only as a runtime operation"
    }

    def "a consistent initial-phase store is still described in the input structure"() {
        when:
        def result = new AddressMapper("head", "inspect", LINKED).processPath(
            [con("head != NULL"), asgn("head.next", "NULL"), der("head.value")],
            [INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT, INITIAL_STATE_CONSTRAINT])

        then:
        result.status() == ResultStatus.SAFE
        result.inputStructure()[1].pointerFields() == [next: NULL]
    }

    def "the input structure stays read-only and independent of the current state"() {
        given:
        def result = map([
            con("head != NULL"), asgn("head.next", "head"), der("head.value")],
            [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        when:
        result.inputStructure().put(2, result.object(1))

        then:
        thrown(UnsupportedOperationException)

        when:
        result.inputStructure()[1].pointerFields().put("next", NULL)

        then:
        thrown(UnsupportedOperationException)

        when:
        result.object(1).pointerFields().put("next", NULL)

        then:
        thrown(UnsupportedOperationException)
        result.inputStructure()[1] != result.object(1)
        result.inputStructure()[1].address() == result.object(1).address()
    }

    def "repeated mapping of one path gives equal snapshots"() {
        given:
        def operations = [con("head != NULL"), asgn("head.next", "NULL"), asgn("head.value", "5"), der("head.value")]
        def phases = [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION]

        when:
        def first = map(operations, phases)
        def second = map(operations, phases)

        then:
        first.objects() == second.objects()
        first.inputStructure() == second.inputStructure()
        first.variables() == second.variables()
        first.object(1).pointerFields() == [next: NULL]
        first.object(1).scalarFields() == [value: 5]
        first.inputStructure()[1].pointerFields() == [:]
        first.inputStructure()[1].scalarFields() == [:]
    }

    def "an object materialized by an overwritten read stays in the input structure"() {
        when:
        def result = map([
                con("head != NULL"), asgn("current", "head.next"),
                asgn("current", "head"), der("current.value")],
                [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION,
                 RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.variables() == [head: AT_1, current: AT_1]
        result.objects().keySet() == [1, 2] as Set
        result.object(1).pointerFields() == [next: AT_2]
        result.object(2).pointerFields() == [:]
        result.memory() == [1: [next: 2], 2: [:]]
    }

    private static MappingResult map(
            List<PathOperation> operations, List<OperationPhase> phases) {
        new AddressMapper("head", "inspect", LINKED).processPath(operations, phases)
    }

    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
}
