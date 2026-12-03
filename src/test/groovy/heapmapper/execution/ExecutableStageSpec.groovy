package heapmapper.execution

import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgMethod
import heapmapper.cpg.CpgNode
import heapmapper.cpg.CpgSlice
import heapmapper.cpg.CpgTarget
import heapmapper.cpg.CpgTypeDecl
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.generator.GeneratedTestData
import heapmapper.model.FieldModel
import heapmapper.model.ResultStatus
import heapmapper.model.StructureModel
import heapmapper.model.ViolationKind
import spock.lang.Requires
import spock.lang.Specification
import spock.lang.Unroll

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT

@Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
class ExecutableStageSpec extends Specification {

    private static final StructureModel CELL = new StructureModel("Cell", [
        FieldModel.intField("value"),
        FieldModel.pointerField("next", "Cell")
    ])

    def "contract validator distinguishes field read and free targets"() {
        given:
        def fieldSource = fixture("safe.c")
        def freeSource = fixture("free_linked.c")

        when:
        def fieldContract = new ExecutableContractValidator().validate(
            request(fieldSource, 9, 18, safeData(fieldSource, 9, 18)))
        def freeContract = new ExecutableContractValidator().validate(
            freeRequest(freeSource, 10, 5, linkedFreeData(freeSource, 10, 5), true, false))

        then:
        fieldContract.targetOperation() instanceof ExecutableContractValidator.FieldReadTarget
        freeContract.targetOperation() instanceof ExecutableContractValidator.FreeTarget
        (freeContract.targetOperation() as ExecutableContractValidator.FreeTarget)
            .argumentSymbol().name() == "second"
    }

    def "instruments a temporary C copy, reaches the target, and preserves the source"() {
        given:
        def source = fixture("safe.c")
        def original = Files.readAllBytes(source)
        def request = request(source, 9, 18, safeData(source, 9, 18))

        when:
        def result = stage().execute(request)

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.markerReached()
        result.exitCode() == 0
        result.expectedDiagnosticMatched()
        result.runtimeOutput().contains(ExecutableStage.MARKER)
        Files.readAllBytes(source) == original
    }

    def "locates and instruments one target free through a linked-object alias"() {
        given:
        def source = fixture("free_linked.c")
        def original = Files.readAllBytes(source)
        def data = linkedFreeData(source, 10, 5)

        when:
        def result = stage().execute(freeRequest(source, 10, 5, data, true, false))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.markerReached()
        result.exitCode() == 0
        result.expectedDiagnosticMatched()
        result.runtimeOutput().contains(ExecutableStage.MARKER)
        Files.readAllBytes(source) == original
    }

    def "accepts an unresolved Joern result type for AST-confirmed standard free"() {
        given:
        def source = fixture("free_linked.c")
        def data = linkedFreeData(source, 10, 5)

        when:
        def result = stage().execute(
            freeRequest(source, 10, 5, data, true, false, "unresolved:ANY"))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.expectedDiagnosticMatched()
    }

    def "rejects a user-defined function named free despite unresolved Joern type"() {
        given:
        def source = fixture("user_defined_free.c")

        when:
        def result = stage().execute(
            freeRequest(source, 11, 5, safeData(source, 11, 5), false, false,
                "unresolved:ANY"))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic() == "target free resolves to a user-defined function"
    }

    def "rejects a C++ free target before new-delete materialization"() {
        given:
        def source = fixture("free_with_unrelated_user_free.cpp")

        when:
        def result = stage().execute(
            freeRequest(source, 15, 5, safeData(source, 15, 5), false, false,
                "unresolved:ANY"))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic() ==
            "C++ target free is unsupported with new/delete object materialization"
    }

    def "rejects free when the linked declaration has unknown provenance"() {
        given:
        def source = fixture("declared_free.c")

        when:
        def result = stage().execute(
            freeRequest(source, 9, 5, safeData(source, 9, 5), false, false,
                "unresolved:ANY"))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic() == "target free declaration has unknown library provenance"
    }

    def "still rejects a non-void resolved type for standard free"() {
        given:
        def source = fixture("free_linked.c")

        when:
        def result = stage().execute(
            freeRequest(source, 10, 5, safeData(source, 10, 5), false, false,
                "builtin:int"))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic() == "target free result type must be builtin:void"
    }

    def "correlates target double free with the first source frame after interceptor"() {
        given:
        def source = fixture("double_free.c")
        def data = doubleFreeData(source, 10, 5)

        when:
        def result = stage().execute(freeRequest(source, 10, 5, data, false, true))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_ASAN_ERROR
        result.markerReached()
        result.sanitizerViolationKind() == ViolationKind.DOUBLE_FREE
        result.expectedDiagnosticMatched()
        result.runtimeOutput().readLines().any { line ->
            line.stripLeading().startsWith("#1 ") &&
                line.contains(source.toString() + ":10:")
        }
    }

    def "compiles and executes a supported C++ target"() {
        given:
        def source = fixture("safe.cpp")

        expect:
        stage().execute(request(source, 11, 23, safeData(source, 11, 23))).status() ==
            ExecutableTestResult.Status.TARGET_REACHED
    }

    @Unroll
    def "materializes C++ graph with #label"() {
        given:
        def source = fixture("cpp_graph.cpp")
        def data = graphData(source, 20, 11, objects)

        when:
        def result = stage().execute(request(source, 20, 11, data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.markerReached()
        result.exitCode() == 0
        result.expectedDiagnosticMatched()
        !result.runtimeOutput().toLowerCase().contains("addresssanitizer")

        where:
        label                 | objects
        "one null-linked node" | [graphObject("object_1", 7, nullPointer())]
        "a linked pair"        | [
            graphObject("object_1", 7, objectReference("object_2")),
            graphObject("object_2", 19, nullPointer())
        ]
        "a two-node cycle"     | [
            graphObject("object_1", 7, objectReference("object_2")),
            graphObject("object_2", 19, objectReference("object_1"))
        ]
    }

    def "deletes each C++ harness object exactly once after normal target return"() {
        given:
        def source = fixture("cpp_cleanup.cpp")
        def objects = [
            graphObject("object_1", 7, objectReference("object_2")),
            graphObject("object_2", 19, nullPointer())
        ]

        when:
        def result = stage().execute(
            request(source, 27, 11, graphData(source, 27, 11, objects)))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.expectedDiagnosticMatched()
        !result.runtimeOutput().toLowerCase().contains("addresssanitizer")
    }

    def "reports that a guarded target was not reached"() {
        given:
        def source = fixture("not_reached.c")
        def data = data(source, 10, 18, new GeneratedTestData.NullPointer(BACKEND_WITNESS),
            [], ResultStatus.VIOLATION, ViolationKind.NULL_DEREFERENCE)

        when:
        def result = stage().execute(request(source, 10, 18, data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_NOT_REACHED
        !result.markerReached()
        result.exitCode() == 0
        !result.expectedDiagnosticMatched()
    }

    def "correlates an AddressSanitizer error with the target operation"() {
        given:
        def source = fixture("uaf.c")
        def data = data(source, 11, 18, reference(), [object()],
            ResultStatus.VIOLATION, ViolationKind.USE_AFTER_FREE)

        when:
        def result = stage().execute(request(source, 11, 18, data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_ASAN_ERROR
        result.markerReached()
        result.sanitizerViolationKind() == ViolationKind.USE_AFTER_FREE
        result.expectedDiagnosticMatched()
        result.runtimeOutput().contains(source.toString() + ":11:")
    }

    def "keeps an earlier AddressSanitizer error separate from the target"() {
        given:
        def source = fixture("unrelated_uaf.c")
        def data = safeData(source, 13, 18)

        when:
        def result = stage().execute(request(source, 13, 18, data))

        then:
        result.status() == ExecutableTestResult.Status.UNRELATED_ASAN_ERROR
        !result.markerReached()
        result.sanitizerViolationKind() == ViolationKind.USE_AFTER_FREE
        !result.expectedDiagnosticMatched()
    }

    def "reports a missing expected diagnostic separately from marker reach"() {
        given:
        def source = fixture("safe.c")
        def data = data(source, 9, 18, reference(), [object()],
            ResultStatus.VIOLATION, ViolationKind.USE_AFTER_FREE)

        when:
        def result = stage().execute(request(source, 9, 18, data))

        then:
        result.status() == ExecutableTestResult.Status.NO_EXPECTED_DIAGNOSTIC
        result.markerReached()
        !result.expectedDiagnosticMatched()
    }

    def "returns compiler diagnostics for a valid source with an unresolved dependency"() {
        given:
        def source = fixture("compile_error.c")

        when:
        def result = stage().execute(request(source, 12, 18, safeData(source, 12, 18)))

        then:
        result.status() == ExecutableTestResult.Status.COMPILE_ERROR
        result.compilerOutput().contains("missing_dependency")
    }

    def "enforces the execution timeout before an unreached target"() {
        given:
        def source = fixture("timeout.c")
        def configuration = new ExecutableTestConfiguration(
            "/usr/bin/clang",
            Duration.ofSeconds(10),
            Duration.ofSeconds(20),
            Duration.ofMillis(200),
            4 * 1024 * 1024,
            512 * 1024 * 1024
        )

        when:
        def result = new ExecutableStage(configuration).execute(
            request(source, 10, 18, safeData(source, 10, 18)))

        then:
        result.status() == ExecutableTestResult.Status.TIMEOUT
        !result.markerReached()
    }

    def "requires the exact AST column instead of searching diagnostic text"() {
        given:
        def source = fixture("safe.c")

        when:
        def result = stage().execute(request(source, 9, 17, safeData(source, 9, 17)))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic().contains("exactly one matching MemberExpr")
    }

    def "requires the exact AST column for a target free call"() {
        given:
        def source = fixture("free_linked.c")
        def data = linkedFreeData(source, 10, 6)

        when:
        def result = stage().execute(freeRequest(source, 10, 6, data, true, false))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic().contains("exactly one matching free CallExpr")
    }

    def "rejects a multiline expression statement"() {
        given:
        def source = fixture("multiline.c")

        when:
        def result = stage().execute(request(source, 10, 15, safeData(source, 10, 15)))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic().contains("single-line")
    }

    def "rejects a statement with another potentially faulting AST operation"() {
        given:
        def source = fixture("ambiguous_statement.c")

        when:
        def result = stage().execute(request(source, 9, 21, safeData(source, 9, 21)))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.diagnostic().contains("another potentially faulting AST operation")
    }

    @Unroll
    def "rejects incompatible CPG signature: #label"() {
        given:
        def source = fixture("safe.c")
        def data = safeData(source, 9, 18)
        def slice = slice(source, 9, 18, parameterCount, parameterIndex, depth, returnType)

        expect:
        stage().execute(new ExecutableTestRequest(source, slice, data)).status() ==
            ExecutableTestResult.Status.UNSUPPORTED

        where:
        label                  | parameterCount | parameterIndex | depth | returnType
        "multiple parameters" | 2              | 0              | 1     | "builtin:void"
        "nonzero index"       | 1              | 1              | 1     | "builtin:void"
        "pointer depth two"   | 1              | 0              | 2     | "builtin:void"
        "non-void return"     | 1              | 0              | 1     | "builtin:int"
    }

    def "rejects generated root identity that differs from the CPG parameter"() {
        given:
        def source = fixture("safe.c")
        def valid = safeData(source, 9, 18)
        def invalid = new GeneratedTestData(
            "other", valid.targetFunction(), valid.root(), valid.structure(),
            valid.objects(), valid.metadata())

        expect:
        stage().execute(request(source, 9, 18, invalid)).status() ==
            ExecutableTestResult.Status.UNSUPPORTED
    }

    private static ExecutableStage stage() {
        new ExecutableStage(new ExecutableTestConfiguration(
            "/usr/bin/clang",
            Duration.ofSeconds(10),
            Duration.ofSeconds(20),
            Duration.ofSeconds(5),
            4 * 1024 * 1024,
            512 * 1024 * 1024
        ))
    }

    private static ExecutableTestRequest request(
        Path source, int line, int column, GeneratedTestData data
    ) {
        new ExecutableTestRequest(source, slice(source, line, column, 1, 0, 1,
            "builtin:void"), data)
    }

    private static ExecutableTestRequest freeRequest(
        Path source,
        int line,
        int column,
        GeneratedTestData data,
        boolean aliasTarget,
        boolean priorFree,
        String targetType = "builtin:void"
    ) {
        new ExecutableTestRequest(
            source, freeSlice(source, line, column, aliasTarget, priorFree, targetType), data)
    }

    private static CpgSlice slice(
        Path source,
        int line,
        int column,
        int parameterCount,
        int parameterIndex,
        int depth,
        String returnType
    ) {
        def file = source.toString()
        def targetLocation = new SourceLocation(file, line, column)
        def parameter = new CpgMethod.Parameter(
            "parameter:head", "head", "type:Cell", depth, parameterIndex,
            new SourceLocation(file, 8, 19))
        def parameters = [parameter]
        if (parameterCount == 2) {
            parameters << new CpgMethod.Parameter(
                "parameter:flag", "flag", "builtin:int", 0, 1,
                new SourceLocation(file, 8, 31))
        }
        def root = new CpgNode.Symbol(
            "symbol:head", parameter.id(), "head", "type:Cell", depth)
        def field = new CpgExpression.FieldRef(
            root.id(), "value", "type:Cell", "builtin:int")
        def target = new CpgNode(
            "node:target", CpgNode.Kind.TARGET, "diagnostic text is not parsed",
            "builtin:int", targetLocation, [], [root], [
                new CpgNode.FieldAccess(root.id(), "value", "type:Cell", "builtin:int",
                    CpgNode.AccessKind.READ)
            ], field, null)
        def type = new CpgTypeDecl(
            "type:Cell", "Cell", CpgTypeDecl.Kind.STRUCT,
            new SourceLocation(file, 3, 16), [
                new CpgTypeDecl.Field("value", CpgTypeDecl.FieldKind.INTEGER,
                    "builtin:int", null, 0, new SourceLocation(file, 4, 9)),
                new CpgTypeDecl.Field("next", CpgTypeDecl.FieldKind.POINTER,
                    "type:Cell:pointer:1", "type:Cell", 1,
                    new SourceLocation(file, 5, 18))
            ])
        new CpgSlice(
            1,
            new CpgTarget(new TargetPoint("inspect", targetLocation), target.id()),
            new CpgMethod("method:inspect", "inspect", "inspect", returnType,
                new SourceLocation(file, 8, 1), parameters),
            [type], [target], [])
    }

    private static CpgSlice freeSlice(
        Path source,
        int line,
        int column,
        boolean aliasTarget,
        boolean priorFree,
        String targetType
    ) {
        def file = source.toString()
        def targetLocation = new SourceLocation(file, line, column)
        def parameter = new CpgMethod.Parameter(
            "parameter:head", "head", "type:Cell", 1, 0,
            new SourceLocation(file, 8, 19))
        def root = new CpgNode.Symbol(
            "symbol:head", parameter.id(), "head", "type:Cell", 1)
        def nodes = []
        def argument = root

        if (aliasTarget) {
            argument = new CpgNode.Symbol(
                "symbol:second", "node:alias", "second", "type:Cell", 1)
            def next = new CpgExpression.FieldRef(
                root.id(), "next", "type:Cell", "type:Cell:pointer:1")
            nodes << new CpgNode(
                "node:alias", CpgNode.Kind.ASSIGNMENT, "second = head->next", null,
                new SourceLocation(file, line - 1, 5), [argument], [root], [
                    new CpgNode.FieldAccess(
                        root.id(), "next", "type:Cell", "type:Cell:pointer:1",
                        CpgNode.AccessKind.READ)
                ], new CpgExpression.Binary(
                    CpgExpression.BinaryOperator.ASSIGN,
                    new CpgExpression.SymbolRef(argument.id()), next), null)
        }
        if (priorFree) {
            nodes << new CpgNode(
                "node:runtime-free", CpgNode.Kind.DEALLOCATION, "free(head)",
                "builtin:void", new SourceLocation(file, line - 1, 5), [], [root], [],
                null, new CpgNode.Call(
                    "free", "free", CpgNode.CallKind.FREE, [root.id()]))
        }
        def target = new CpgNode(
            "node:target", CpgNode.Kind.TARGET, "free(${argument.name()})".toString(),
            targetType, targetLocation, [], [argument], [], null,
            new CpgNode.Call(
                "free", "free", CpgNode.CallKind.FREE, [argument.id()]))
        nodes << target

        def type = new CpgTypeDecl(
            "type:Cell", "Cell", CpgTypeDecl.Kind.STRUCT,
            new SourceLocation(file, 3, 16), [
                new CpgTypeDecl.Field("value", CpgTypeDecl.FieldKind.INTEGER,
                    "builtin:int", null, 0, new SourceLocation(file, 4, 9)),
                new CpgTypeDecl.Field("next", CpgTypeDecl.FieldKind.POINTER,
                    "type:Cell:pointer:1", "type:Cell", 1,
                    new SourceLocation(file, 5, 18))
            ])
        new CpgSlice(
            1,
            new CpgTarget(new TargetPoint("inspect", targetLocation), target.id()),
            new CpgMethod("method:inspect", "inspect", "inspect", "builtin:void",
                new SourceLocation(file, 8, 1), [parameter]),
            [type], nodes, [])
    }

    private static GeneratedTestData safeData(Path source, int line, int column) {
        data(source, line, column, reference(), [object()], ResultStatus.SAFE, null)
    }

    private static GeneratedTestData linkedFreeData(Path source, int line, int column) {
        def location = new SourceLocation(source.toString(), line, column)
        def second = new GeneratedTestData.ObjectReference("object_2", BACKEND_WITNESS)
        new GeneratedTestData(
            "head",
            "inspect",
            reference(),
            CELL,
            [object("object_1", second), object("object_2",
                new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT))],
            new GeneratedTestData.GenerationMetadata(
                ResultStatus.SAFE,
                null,
                null,
                [object_1: 4096, object_2: 8192],
                [
                    provenance(0, OperationPhase.RUNTIME_PATH_OPERATION,
                        new SourceLocation(source.toString(), line - 1, 5), "node:alias",
                        "runtime pointer alias"),
                    provenance(1, OperationPhase.TARGET_OPERATION, location, "node:target",
                        "target free")
                ]
            )
        )
    }

    private static GeneratedTestData doubleFreeData(Path source, int line, int column) {
        def location = new SourceLocation(source.toString(), line, column)
        new GeneratedTestData(
            "head",
            "inspect",
            reference(),
            CELL,
            [object()],
            new GeneratedTestData.GenerationMetadata(
                ResultStatus.VIOLATION,
                ViolationKind.DOUBLE_FREE,
                1,
                [object_1: 4096],
                [
                    provenance(0, OperationPhase.RUNTIME_PATH_OPERATION,
                        new SourceLocation(source.toString(), line - 1, 5),
                        "node:runtime-free", "runtime free"),
                    provenance(1, OperationPhase.TARGET_OPERATION, location, "node:target",
                        "target free")
                ]
            )
        )
    }

    private static GeneratedTestData graphData(
        Path source,
        int line,
        int column,
        List<GeneratedTestData.HeapObject> objects
    ) {
        def witnesses = new LinkedHashMap<String, Long>()
        objects.eachWithIndex { object, index ->
            witnesses[object.id()] = 4096L * (index + 1)
        }
        new GeneratedTestData(
            "head",
            "inspect",
            objectReference("object_1"),
            CELL,
            objects,
            new GeneratedTestData.GenerationMetadata(
                ResultStatus.SAFE,
                null,
                null,
                witnesses,
                [provenance(0, OperationPhase.TARGET_OPERATION,
                    new SourceLocation(source.toString(), line, column),
                    "node:target", "target field read")]
            )
        )
    }

    private static GeneratedTestData data(
        Path source,
        int line,
        int column,
        GeneratedTestData.PointerValue root,
        List<GeneratedTestData.HeapObject> objects,
        ResultStatus status,
        ViolationKind violation
    ) {
        def location = new SourceLocation(source.toString(), line, column)
        new GeneratedTestData(
            "head",
            "inspect",
            root,
            CELL,
            objects,
            new GeneratedTestData.GenerationMetadata(
                status,
                violation,
                status == ResultStatus.VIOLATION ? 0 : null,
                objects.isEmpty() ? [:] : [object_1: 4096],
                [new OperationProvenance(
                    0,
                    OperationPhase.TARGET_OPERATION,
                    location,
                    "inspect",
                    ["node:target"],
                    "ignored diagnostic text",
                    "target field read"
                )]
            )
        )
    }

    private static GeneratedTestData.ObjectReference reference() {
        objectReference("object_1")
    }

    private static GeneratedTestData.ObjectReference objectReference(String id) {
        new GeneratedTestData.ObjectReference(id, BACKEND_WITNESS)
    }

    private static GeneratedTestData.NullPointer nullPointer() {
        new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT)
    }

    private static GeneratedTestData.HeapObject object() {
        object("object_1", new GeneratedTestData.NullPointer(UNCONSTRAINED_DEFAULT))
    }

    private static GeneratedTestData.HeapObject object(
        String id,
        GeneratedTestData.PointerValue next
    ) {
        new GeneratedTestData.HeapObject(
            id,
            "Cell",
            [value: new GeneratedTestData.ScalarValue(7, UNCONSTRAINED_DEFAULT)],
            [next: next]
        )
    }

    private static GeneratedTestData.HeapObject graphObject(
        String id,
        int value,
        GeneratedTestData.PointerValue next
    ) {
        new GeneratedTestData.HeapObject(
            id,
            "Cell",
            [value: new GeneratedTestData.ScalarValue(value, BACKEND_WITNESS)],
            [next: next]
        )
    }

    private static OperationProvenance provenance(
        int index,
        OperationPhase phase,
        SourceLocation location,
        String nodeId,
        String explanation
    ) {
        new OperationProvenance(
            index, phase, location, "inspect", [nodeId], "ignored diagnostic text", explanation)
    }

    private static Path fixture(String name) {
        Path.of("src/test/resources/executable", name).toAbsolutePath().normalize()
    }
}
