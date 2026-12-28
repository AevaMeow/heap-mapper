package heapmapper

import heapmapper.mapper.AddressMapper
import heapmapper.model.AllocationFamily
import heapmapper.model.InfeasiblePathException
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MappingResult
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.model.ViolationKind
import spock.lang.Specification

import static heapmapper.extractor.OperationPhase.INITIAL_STATE_CONSTRAINT
import static heapmapper.extractor.OperationPhase.RUNTIME_PATH_OPERATION
import static heapmapper.extractor.OperationPhase.TARGET_OPERATION

class AllocationFamilySpec extends Specification {

    private static final def NULL = new PointerValue.NullPtr()
    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)

    def "an object created by #creation is a heap object of the #family family outside the input structure"() {
        when:
        def result = map([creation(creation, "x")])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().keySet() == [1] as Set
        result.object(1).origin() == MemoryOrigin.HEAP
        result.object(1).allocationFamily() == family
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).endReason() == null
        !result.object(1).input()
        result.inputStructure().isEmpty()
        result.inputAddresses().isEmpty()
        result.variables() == [x: AT_1]

        where:
        creation | family
        "malloc" | AllocationFamily.MALLOC
        "calloc" | AllocationFamily.MALLOC
        "new"    | AllocationFamily.NEW_SCALAR
        "new[]"  | AllocationFamily.NEW_ARRAY
    }

    def "an object created by #creation starts with #description fields"() {
        when:
        def created = map([creation(creation, "x")])
        def result = map([creation(creation, "x"), asgn("y", "x.next"), con("x.key == 0")])

        then:
        created.object(1).pointerFields() == (zeroed ? [next: NULL] : [:])
        created.object(1).scalarFields() == (zeroed ? [key: 0] : [:])

        and:
        result.status() == ResultStatus.SAFE
        result.variables()["y"] == (zeroed ? NULL : AT_2)
        result.objects().size() == (zeroed ? 1 : 2)

        where:
        creation | zeroed | description
        "malloc" | false  | "unknown"
        "calloc" | true   | "zero"
        "new"    | false  | "unknown"
        "new[]"  | false  | "unknown"
    }

    def "input objects get the #family family chosen for the input, in the current state and in the input structure"() {
        when:
        def result = new AddressMapper("p", "target_function", StructureModel.defaultNode(), family)
                .processPath([con("p != NULL"), asgn("x", "p.next")])

        then:
        result.object(1).allocationFamily() == family
        result.object(2).allocationFamily() == family
        result.inputStructure().get(1).allocationFamily() == family
        result.inputStructure().get(2).allocationFamily() == family
        result.object(1).input()
        result.object(2).input()

        and:
        new AddressMapper().processPath([con("p != NULL")]).object(1).allocationFamily() ==
                AllocationFamily.MALLOC

        where:
        family << [AllocationFamily.MALLOC, AllocationFamily.NEW_SCALAR]
    }

    def "an input allocation family of #family is refused because the harness cannot materialize it"() {
        when:
        new AddressMapper("p", "target_function", StructureModel.defaultNode(), family)

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("MALLOC or NEW_SCALAR")

        where:
        family << [AllocationFamily.NONE, AllocationFamily.UNKNOWN, AllocationFamily.NEW_ARRAY]
    }

    def "the end of the lifetime by #end keeps the family and the address of the object created by #creation"() {
        when:
        def result = map([creation(creation, "x"), deallocation(end, "x")])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).address() == 1
        result.object(1).allocationFamily() == family
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED
        result.object(1).origin() == MemoryOrigin.HEAP
        result.variables() == [x: AT_1]

        where:
        creation | end       | family
        "malloc" | "free"    | AllocationFamily.MALLOC
        "calloc" | "free"    | AllocationFamily.MALLOC
        "new"    | "delete"  | AllocationFamily.NEW_SCALAR
        "new[]"  | "delete[]" | AllocationFamily.NEW_ARRAY
    }

    def "#operation of an object created by #creation is refused as a mismatch of the allocation family"() {
        when:
        map([creation(creation, "x"), deallocation(operation, "x")])

        then:
        def error = thrown(IllegalArgumentException)
        !(error instanceof InfeasiblePathException)
        error.message == operation + " does not apply to the " + family + " object 1 referenced by x"

        where:
        creation | operation  | family
        "malloc" | "delete"   | AllocationFamily.MALLOC
        "malloc" | "delete[]" | AllocationFamily.MALLOC
        "calloc" | "delete"   | AllocationFamily.MALLOC
        "calloc" | "delete[]" | AllocationFamily.MALLOC
        "new"    | "free"     | AllocationFamily.NEW_SCALAR
        "new"    | "delete[]" | AllocationFamily.NEW_SCALAR
        "new[]"  | "free"     | AllocationFamily.NEW_ARRAY
        "new[]"  | "delete"   | AllocationFamily.NEW_ARRAY
    }

    def "a refused deallocation leaves the object alive"() {
        given:
        def mapper = new AddressMapper()

        when:
        mapper.processPath([creation("malloc", "m")])
        mapper.processPath([deallocation("delete", "m")])

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "delete does not apply to the MALLOC object 1 referenced by m"

        when:
        def result = mapper.processPath([der("m.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(1).allocationFamily() == AllocationFamily.MALLOC
    }

    def "#operation of NULL has no effect"() {
        when:
        def result = map([con("p == NULL"), deallocation(operation, "p")])

        then:
        result.status() == ResultStatus.SAFE
        result.objects().isEmpty()
        result.variables() == [p: NULL]

        where:
        operation << ["free", "delete", "delete[]"]
    }

    def "a second #operation of the same object is reported as a double deallocation"() {
        when:
        def result = map([creation(creation, "x"), deallocation(operation, "x"),
                          deallocation(operation, "x")])

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.DOUBLE_FREE
        result.terminalOperationIndex() == 2
        result.diagnostic() == "double " + operation + " of pointer x"
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).allocationFamily() == family

        where:
        creation | operation   | family
        "malloc" | "free"      | AllocationFamily.MALLOC
        "new"    | "delete"    | AllocationFamily.NEW_SCALAR
        "new[]"  | "delete[]"  | AllocationFamily.NEW_ARRAY
    }

    def "a wrong deallocation after the lifetime ended is refused, not reported as a double deallocation"() {
        when:
        map([creation("new", "n"), deallocation("delete", "n"), deallocation("free", "n")])

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "free does not apply to the NEW_SCALAR object 1 referenced by n"
    }

    def "a pointer copy keeps the object and its #family family"() {
        when:
        def result = map([creation(creation, "x"), asgn("a", "x"), asgn("b", "a"),
                          deallocation(operation, "b")])

        then:
        result.objects().keySet() == [1] as Set
        result.object(1).allocationFamily() == family
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.variables() == [x: AT_1, a: AT_1, b: AT_1]

        where:
        creation | operation | family
        "malloc" | "free"    | AllocationFamily.MALLOC
        "new"    | "delete"  | AllocationFamily.NEW_SCALAR
    }

    def "several references to one object share one lifetime and one family"() {
        when:
        def result = map([creation("new", "n"), asgn("a", "n"), asgn("b", "n"),
                          deallocation("delete", "a"), der("b.key")])

        then:
        result.status() == ResultStatus.VIOLATION
        result.violationKind() == ViolationKind.USE_AFTER_FREE
        result.object(1).allocationFamily() == AllocationFamily.NEW_SCALAR
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED
    }

    def "independent objects keep their own families"() {
        when:
        def result = map([creation("malloc", "m"), creation("new", "n"), creation("new[]", "arr"),
                          deallocation("delete", "n"), der("m.key")])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).allocationFamily() == AllocationFamily.MALLOC
        result.object(1).lifetime() == LifetimeState.LIVE
        result.object(2).allocationFamily() == AllocationFamily.NEW_SCALAR
        result.object(2).lifetime() == LifetimeState.EXPIRED
        result.object(3).allocationFamily() == AllocationFamily.NEW_ARRAY
        result.object(3).lifetime() == LifetimeState.LIVE
    }

    def "the input structure keeps the #family family of the input while the current object ends its lifetime"() {
        when:
        def result = new AddressMapper("p", "target_function", StructureModel.defaultNode(), family)
                .processPath([con("p != NULL"), asgn("p.next", "NULL"), deallocation(operation, "p")],
                        [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, TARGET_OPERATION])

        then:
        result.status() == ResultStatus.SAFE
        result.object(1).allocationFamily() == family
        result.object(1).lifetime() == LifetimeState.EXPIRED
        result.object(1).endReason() == LifetimeEndReason.DEALLOCATED
        result.object(1).pointerFields() == [next: NULL]
        result.inputStructure().get(1).allocationFamily() == family
        result.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        result.inputStructure().get(1).endReason() == null
        result.inputStructure().get(1).pointerFields().isEmpty()

        where:
        family                      | operation
        AllocationFamily.MALLOC     | "free"
        AllocationFamily.NEW_SCALAR | "delete"
    }

    def "#operation of a #origin object is refused because it is not a heap object"() {
        when:
        map([new PathOperation.AddrOf("local", origin), deallocation(operation, "local")])

        then:
        def error = thrown(IllegalArgumentException)
        error.message == operation + " does not apply to the " + origin + " object 1 referenced by local"

        where:
        operation  | origin
        "free"     | MemoryOrigin.AUTOMATIC
        "delete"   | MemoryOrigin.AUTOMATIC
        "delete[]" | MemoryOrigin.AUTOMATIC
        "delete"   | MemoryOrigin.STATIC
    }

    def "a document of the earlier format maps identically with the default and the explicit MALLOC policy"() {
        given:
        def operations = [con("p != NULL"), asgn("x", "p.next"), con("x.key == 5"), deallocation("free", "x")]
        def phases = [INITIAL_STATE_CONSTRAINT, RUNTIME_PATH_OPERATION, RUNTIME_PATH_OPERATION, TARGET_OPERATION]

        when:
        def legacy = new AddressMapper().processPath(operations, phases)
        def explicit = new AddressMapper("p", "target_function", StructureModel.defaultNode(),
                AllocationFamily.MALLOC).processPath(operations, phases)

        then:
        legacy.objects() == explicit.objects()
        legacy.inputStructure() == explicit.inputStructure()
        legacy.variables() == explicit.variables()
        legacy.object(2).allocationFamily() == AllocationFamily.MALLOC
        legacy.object(2).endReason() == LifetimeEndReason.DEALLOCATED
    }

    private static PathOperation creation(String kind, String variable) {
        switch (kind) {
            case "malloc": return new PathOperation.Malloc(variable)
            case "calloc": return new PathOperation.Calloc(variable)
            case "new": return new PathOperation.New(variable)
            case "new[]": return new PathOperation.NewArray(variable)
            default: throw new IllegalArgumentException("unknown creation: " + kind)
        }
    }

    private static PathOperation deallocation(String kind, String variable) {
        switch (kind) {
            case "free": return new PathOperation.Free(variable)
            case "delete": return new PathOperation.Delete(variable)
            case "delete[]": return new PathOperation.DeleteArray(variable)
            default: throw new IllegalArgumentException("unknown deallocation: " + kind)
        }
    }

    private static MappingResult map(List<PathOperation> operations) {
        new AddressMapper().processPath(operations)
    }

    private static PathOperation con(String expr) { new PathOperation.Constraint(expr) }
    private static PathOperation asgn(String lhs, String rhs) { new PathOperation.Assign(lhs, rhs) }
    private static PathOperation der(String expr) { new PathOperation.Deref(expr) }
}
