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
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.Set
import java.util.UUID

import static heapmapper.execution.InputOwnership.FUNCTION_OWNED
import static heapmapper.execution.InputOwnership.HARNESS_OWNED
import static heapmapper.execution.InputOwnership.UNSPECIFIED
import static heapmapper.execution.LeakCheckStatus.INCOMPLETE
import static heapmapper.execution.LeakCheckStatus.NOT_APPLICABLE
import static heapmapper.execution.LeakCheckStatus.NOT_REPORTED
import static heapmapper.execution.LeakCheckStatus.OWNERSHIP_UNSPECIFIED
import static heapmapper.execution.LeakCheckStatus.OTHER_DIAGNOSTIC
import static heapmapper.execution.LeakCheckStatus.REPORTED
import static heapmapper.execution.LeakCheckStatus.UNAVAILABLE
import static heapmapper.execution.LeakRefusalReason.CPP_TARGET
import static heapmapper.execution.LeakRefusalReason.EXECUTION_UNSUPPORTED
import static heapmapper.execution.LeakRefusalReason.FUNCTION_OWNED_UNSUPPORTED
import static heapmapper.execution.LeakRefusalReason.PATH_RELEASES_INPUT
import static heapmapper.execution.LeakSanitizerAvailability.Status.AVAILABLE
import static heapmapper.generator.GeneratedTestData.ValueOrigin.BACKEND_WITNESS
import static heapmapper.generator.GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT

@Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
class ExecutableStageSpec extends Specification {

    @spock.lang.TempDir
    Path temp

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

    def "keeps an AddressSanitizer error after the reached target apart from the target: the marker is reached, the report is not correlated"() {
        given:
        def source = fixture("free_then_use.c")
        def data = linkedFreeData(source, 10, 5)

        when:
        def result = stage().execute(freeRequest(source, 10, 5, data, true, false))

        then:
        result.status() == ExecutableTestResult.Status.UNRELATED_ASAN_ERROR
        result.markerReached()
        result.sanitizerViolationKind() == ViolationKind.USE_AFTER_FREE
        !result.expectedDiagnosticMatched()
        result.exitCode() == 134
        result.diagnostic() == "AddressSanitizer reported an error not correlated with the target"
        def marker = result.runtimeOutput().indexOf(ExecutableStage.MARKER)
        def report = result.runtimeOutput().indexOf("ERROR: AddressSanitizer")
        marker >= 0 && marker < report
        result.runtimeOutput().contains(source.toString() + ":11:")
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

    def "the leak check is not requested by default and the run keeps its environment"() {
        given:
        def source = fixture("safe.c")

        when:
        def result = stage().execute(request(source, 9, 18, safeData(source, 9, 18)))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.leakCheck().status() == LeakCheckStatus.NOT_REQUESTED
        !result.leakCheck().requested()
        !result.leakCheck().applied()
        result.leakCheck().ownership() == UNSPECIFIED
        result.leakCheck().availability() == null
        result.leakCheck().refusalReason() == null
        result.leakCheck().modelReleasedInputObjects().isEmpty()
        stageConfiguration().runtimeEnvironment().get("ASAN_OPTIONS").startsWith("detect_leaks=0")
    }

    def "HARNESS_OWNED releases #count input object(s) after the target and LeakSanitizer reports nothing"() {
        given:
        def source = fixture("safe.c")
        def data = objects.size() == 1 ? safeData(source, 9, 18) : graphData(source, 9, 18, objects)

        when:
        def result = leakStage(HARNESS_OWNED).execute(request(source, 9, 18, data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.diagnostic() == "execution reached the target marker without an ASan error"
        result.leakCheck().status() == LeakCheckStatus.NOT_REPORTED
        result.leakCheck().requested()
        result.leakCheck().applied()
        result.leakCheck().ownership() == HARNESS_OWNED
        result.leakCheck().targetReached()
        result.leakCheck().exitCode() == 0
        !result.leakCheck().timedOut()
        !result.leakCheck().outputLimitExceeded()
        result.leakCheck().leakedObjects() == null
        result.leakCheck().reportLines().isEmpty()
        result.leakCheck().refusalReason() == null
        result.leakCheck().modelReleasedInputObjects().isEmpty()
        result.leakCheck().availability().status() == AVAILABLE
        result.leakCheck().diagnostic().contains("not a proof that no leak exists")
        result.leakCheck().diagnostic().contains("user contract for the whole call, the model covers the path up to the target only")

        where:
        count | objects
        1     | [graphObject("object_1", 7, nullPointer())]
        2     | [graphObject("object_1", 7, objectReference("object_2")), graphObject("object_2", 19, nullPointer())]
        3     | [graphObject("object_1", 7, objectReference("object_2")), graphObject("object_2", 19, objectReference("object_3")), graphObject("object_3", 3, nullPointer())]
        3     | [graphObject("object_1", 7, objectReference("object_2")), graphObject("object_2", 19, objectReference("object_3")), graphObject("object_3", 3, objectReference("object_1"))]
    }

    def "two generated objects that denote one input identity through the root are released once each"() {
        given:
        def source = fixture("safe.c")
        def data = data(source, 9, 18, objectReference("object_2"),
                [object("object_1", nullPointer()), graphObject("object_2", 19, objectReference("object_1"))],
                ResultStatus.SAFE, null)

        when:
        def result = leakStage(HARNESS_OWNED).execute(request(source, 9, 18, data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.leakCheck().status() == LeakCheckStatus.NOT_REPORTED
    }

    def "a function that releases its own allocation after the target keeps HARNESS_OWNED clean"() {
        given:
        def source = fixture("frees_own_allocation.c")

        when:
        def result = leakStage(HARNESS_OWNED).execute(request(source, 14, 18, safeData(source, 14, 18)))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.leakCheck().status() == LeakCheckStatus.NOT_REPORTED
        result.leakCheck().leakedObjects() == null
    }

    def "HARNESS_OWNED is not applicable when the modelled path releases an input object, and the harness releases nothing"() {
        given:
        def source = fixture("free_linked.c")
        def data = linkedFreeData(source, 10, 5)
        def request = new ExecutableTestRequest(source,
                freeSlice(source, 10, 5, true, false, "builtin:void"), data, ["object_2"] as Set)

        when:
        def result = leakStage(HARNESS_OWNED).execute(request)

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.leakCheck().status() == LeakCheckStatus.NOT_APPLICABLE
        !result.leakCheck().applied()
        result.leakCheck().refusalReason() == PATH_RELEASES_INPUT
        result.leakCheck().modelReleasedInputObjects() == ["object_2"]
        result.leakCheck().diagnostic().contains("releases [object_2]")
        result.leakCheck().diagnostic().contains("during the whole call")
        !result.runtimeOutput().contains("double-free")
    }

    def "HARNESS_OWNED on a function that releases the input only after the target: the model cannot see it, the run shows the contradiction"() {
        given:
        def source = fixture("free_after_target.c")

        when:
        def owned = leakStage(HARNESS_OWNED).execute(request(source, 10, 18, safeData(source, 10, 18)))
        def unspecified = leakStage(UNSPECIFIED).execute(request(source, 10, 18, safeData(source, 10, 18)))
        def ordinary = stage().execute(request(source, 10, 18, safeData(source, 10, 18)))

        then: 'the contract is the user\'s, the model only covers the path up to the target'
        owned.status() == ExecutableTestResult.Status.UNRELATED_ASAN_ERROR
        owned.markerReached()
        owned.sanitizerViolationKind() == ViolationKind.DOUBLE_FREE
        owned.exitCode() == 134
        owned.leakCheck().status() == OTHER_DIAGNOSTIC
        owned.leakCheck().applied()
        owned.leakCheck().targetReached()
        owned.leakCheck().exitCode() == 134
        owned.leakCheck().refusalReason() == null
        owned.leakCheck().modelReleasedInputObjects().isEmpty()
        owned.leakCheck().leakedObjects() == null
        owned.leakCheck().diagnostic().contains("under HARNESS_OWNED a double-free report")
        owned.leakCheck().diagnostic().contains("up to the target does not show")

        and: 'without the contract the same program is an ordinary run with nothing to report'
        unspecified.status() == ExecutableTestResult.Status.TARGET_REACHED
        unspecified.exitCode() == 0
        unspecified.leakCheck().status() == OWNERSHIP_UNSPECIFIED
        unspecified.leakCheck().modelReleasedInputObjects().isEmpty()

        and: 'the default mode is unchanged'
        ordinary.status() == ExecutableTestResult.Status.TARGET_REACHED
        ordinary.exitCode() == 0
        ordinary.leakCheck().status() == LeakCheckStatus.NOT_REQUESTED
    }

    def "FUNCTION_OWNED is a typed refusal and the run keeps the default harness"() {
        given:
        def source = fixture("safe.c")

        when:
        def result = leakStage(FUNCTION_OWNED).execute(request(source, 9, 18, safeData(source, 9, 18)))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.leakCheck().status() == LeakCheckStatus.NOT_APPLICABLE
        !result.leakCheck().applied()
        result.leakCheck().ownership() == FUNCTION_OWNED
        result.leakCheck().refusalReason() == FUNCTION_OWNED_UNSUPPORTED
        result.leakCheck().diagnostic().contains("FUNCTION_OWNED is not supported in this version")
        result.leakCheck().diagnostic().contains("in the probes of the leak check")
    }

    def "UNSPECIFIED ownership runs LeakSanitizer without becoming a statement about the input objects"() {
        given:
        def source = fixture("safe.c")

        when:
        def result = leakStage(UNSPECIFIED).execute(request(source, 9, 18, safeData(source, 9, 18)))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.leakCheck().status() == OWNERSHIP_UNSPECIFIED
        result.leakCheck().applied()
        result.leakCheck().ownership() == UNSPECIFIED
        result.leakCheck().diagnostic().contains("ownership of the input objects is not defined")
        result.leakCheck().diagnostic().contains("not a proof that no leak exists")
    }

    def "HARNESS_OWNED is supported for C targets only"() {
        given:
        def source = fixture("cpp_graph.cpp")
        def data = graphData(source, 20, 11, [graphObject("object_1", 7, nullPointer())])

        when:
        def result = leakStage(HARNESS_OWNED).execute(request(source, 20, 11, data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.leakCheck().status() == LeakCheckStatus.NOT_APPLICABLE
        result.leakCheck().refusalReason() == CPP_TARGET
        result.leakCheck().diagnostic().contains("supported for C targets only")
        result.leakCheck().availability() == null
    }

    def "a runtime without LeakSanitizer makes the check unavailable while the run itself proceeds"() {
        given:
        def source = fixture("safe.c")
        def configuration = new ExecutableTestConfiguration(
                script(controlProgram('echo "LeakSanitizer is not supported on this platform!" >&2; exit 0')),
                Duration.ofSeconds(10), Duration.ofSeconds(20), Duration.ofSeconds(5),
                4 * 1024 * 1024, 512L * 1024 * 1024)

        when:
        def result = new ExecutableStage(configuration, new LeakCheckMode(true, HARNESS_OWNED))
                .execute(request(source, 9, 18, safeData(source, 9, 18)))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_REACHED
        result.exitCode() == 0
        result.leakCheck().status() == UNAVAILABLE
        !result.leakCheck().applied()
        result.leakCheck().targetReached()
        result.leakCheck().availability().status() == LeakSanitizerAvailability.Status.TOOL_UNAVAILABLE
        result.leakCheck().diagnostic().startsWith("LeakSanitizer is not available (TOOL_UNAVAILABLE): the sanitizer runtime reports:")
        !result.runtimeOutput().contains("not supported on this platform")
        stageConfiguration().runtimeEnvironment().get("ASAN_OPTIONS").contains("detect_leaks=0")
    }

    def "the toolchain check reports #status when #situation"() {
        given:
        def source = fixture("safe.c")
        def compiler = situation == "the compiler is missing"
                ? temp.resolve("missing-clang").toString()
                : script(body)
        def configuration = new ExecutableTestConfiguration(compiler,
                Duration.ofSeconds(10), Duration.ofSeconds(3), Duration.ofSeconds(5),
                4 * 1024 * 1024, 512L * 1024 * 1024)

        when:
        def result = new ExecutableStage(configuration, new LeakCheckMode(true, HARNESS_OWNED))
                .execute(request(source, 9, 18, safeData(source, 9, 18)))

        then:
        result.status() == execution
        result.leakCheck().status() == UNAVAILABLE
        !result.leakCheck().applied()
        result.leakCheck().requested()
        result.leakCheck().ownership() == HARNESS_OWNED
        result.leakCheck().availability().status() == status
        result.leakCheck().diagnostic().startsWith("LeakSanitizer is not available (" + status.name() + "): " + detail)
        result.leakCheck().leakedObjects() == null

        where:
        situation                              | body                              | status                                  | detail                                  | execution
        "the compiler is missing"              | null                               | LeakSanitizerAvailability.Status.COMPILER_MISSING          | "the compiler cannot be started: "      | ExecutableTestResult.Status.TEST_FAILURE
        "the sanitizer flags are not accepted" | FAKE_FLAGS                         | LeakSanitizerAvailability.Status.UNSUPPORTED_FLAGS         | "the compiler does not accept the sanitizer flags: " | ExecutableTestResult.Status.TEST_FAILURE
        "the runtime library is not linked"    | FAKE_RUNTIME                       | LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING | "the sanitizer runtime library is not linked: " | ExecutableTestResult.Status.COMPILE_ERROR
        "linking fails for another reason"     | FAKE_LINKER                        | LeakSanitizerAvailability.Status.LINK_ERROR               | "linking the control program failed: "  | ExecutableTestResult.Status.COMPILE_ERROR
        "the runtime library cannot be loaded" | controlProgram('echo "error while loading shared libraries: libasan.so.5: cannot open shared object file: No such file or directory" >&2; exit 127') | LeakSanitizerAvailability.Status.RUNTIME_LIBRARY_MISSING | "the sanitizer runtime library cannot be loaded: " | ExecutableTestResult.Status.TARGET_REACHED
        "the control program does not start"   | controlProgram('', '#!/nonexistent/interpreter') | LeakSanitizerAvailability.Status.START_ERROR              | "the control program did not start: exit code 127" | ExecutableTestResult.Status.TARGET_REACHED
        "the control program is terminated by a signal" | controlProgram('kill -TERM $$') | LeakSanitizerAvailability.Status.START_ERROR          | "the control program was terminated by a signal: exit code 143" | ExecutableTestResult.Status.TARGET_REACHED
        "the control program ends incorrectly" | controlProgram('exit 2')          | LeakSanitizerAvailability.Status.CONTROL_FAILED          | "the control program ended with exit code 2" | ExecutableTestResult.Status.TARGET_REACHED
        "the control program gets a sanitizer error" | controlProgram('echo "==1==ERROR: AddressSanitizer: CHECK failed" >&2; exit 1') | LeakSanitizerAvailability.Status.TOOL_UNAVAILABLE | "the sanitizer runtime reported an error for the clean control program: " | ExecutableTestResult.Status.TARGET_REACHED
    }

    def "the toolchain is checked once per stage whatever the number of targets"() {
        given:
        def source = fixture("safe.c")
        def count = temp.resolve("probe-count.log")
        def stage = new ExecutableStage(
                stageConfiguration(script(COUNTING_COMPILER.replace('@COUNT@', count.toString()))),
                new LeakCheckMode(true, HARNESS_OWNED))

        when:
        def first = stage.execute(request(source, 9, 18, safeData(source, 9, 18)))
        def second = stage.execute(request(source, 9, 18, safeData(source, 9, 18)))

        then:
        first.leakCheck().status() == LeakCheckStatus.NOT_REPORTED
        second.leakCheck().status() == LeakCheckStatus.NOT_REPORTED
        first.leakCheck().availability() == second.leakCheck().availability()
        first.leakCheck().availability().status() == AVAILABLE
        Files.readString(count).readLines() == ["probe"]
    }

    def "the leak result names the reason when the test program was #reason"() {
        given:
        def configuration = new ExecutableTestConfiguration("/usr/bin/clang",
                Duration.ofSeconds(10), Duration.ofSeconds(20),
                reason == "interrupted by the timeout" ? Duration.ofMillis(200) : Duration.ofSeconds(5),
                4 * 1024 * 1024, 512 * 1024 * 1024)
        def source = fixture(reason == "not built" ? "compile_error.c" : "timeout.c")

        when:
        def result = new ExecutableStage(configuration, new LeakCheckMode(true, HARNESS_OWNED))
                .execute(request(source, line, 18, safeData(source, line, 18)))

        then:
        result.status() == status
        result.leakCheck().status() == INCOMPLETE
        result.leakCheck().applied() == applied
        result.leakCheck().timedOut() == timedOut
        result.leakCheck().diagnostic().startsWith("the test program was not built") == notBuilt
        result.leakCheck().availability().status() == AVAILABLE

        where:
        reason                       | status                                   | line | applied | timedOut | notBuilt
        "not built"                  | ExecutableTestResult.Status.COMPILE_ERROR | 12   | false    | false    | true
        "interrupted by the timeout" | ExecutableTestResult.Status.TIMEOUT      | 10   | true     | true     | false
    }

    def "runtime output above the limit makes the leak check incomplete, not a clean result"() {
        given:
        def source = fixture("output_limit.c")
        def configuration = new ExecutableTestConfiguration("/usr/bin/clang", Duration.ofSeconds(10),
                Duration.ofSeconds(20), Duration.ofSeconds(5), 4 * 1024 * 1024, 512L * 1024 * 1024)

        when:
        def result = new ExecutableStage(configuration, new LeakCheckMode(true, HARNESS_OWNED))
                .execute(request(source, 10, 18, safeData(source, 10, 18)))

        then:
        result.status() == ExecutableTestResult.Status.TEST_FAILURE
        result.markerReached()
        result.leakCheck().status() == INCOMPLETE
        result.leakCheck().applied()
        result.leakCheck().outputLimitExceeded()
        !result.leakCheck().timedOut()
        result.leakCheck().leakedObjects() == null
        result.leakCheck().diagnostic().contains("exceeded the configured limit")
    }

    def "a run that does not reach the target keeps the leak observation apart from the target"() {
        given:
        def source = fixture("not_reached.c")
        def data = data(source, 10, 18, new GeneratedTestData.NullPointer(BACKEND_WITNESS),
            [], ResultStatus.VIOLATION, ViolationKind.NULL_DEREFERENCE)

        when:
        def result = leakStage(HARNESS_OWNED).execute(request(source, 10, 18, data))

        then:
        result.status() == ExecutableTestResult.Status.TARGET_NOT_REACHED
        result.exitCode() == 0
        result.leakCheck().status() == LeakCheckStatus.NOT_REPORTED
        result.leakCheck().targetReached() == false
        result.leakCheck().exitCode() == 0
        result.leakCheck().diagnostic().contains("the target was not reached in this run")
    }

    def "a target that cannot be executed makes the leak check not applicable"() {
        given:
        def source = fixture("safe.c")

        when:
        def result = leakStage(HARNESS_OWNED).execute(request(source, 9, 17, safeData(source, 9, 17)))

        then:
        result.status() == ExecutableTestResult.Status.UNSUPPORTED
        result.leakCheck().status() == LeakCheckStatus.NOT_APPLICABLE
        result.leakCheck().refusalReason() == EXECUTION_UNSUPPORTED
        result.leakCheck().diagnostic().startsWith("execution is unsupported, so the leak check was not run")
    }

    def "the leak result of one run does not leak into the next run of the same stage"() {
        given:
        def source = fixture("safe.c")
        def stage = leakStage(HARNESS_OWNED)

        when:
        def first = stage.execute(request(source, 9, 18, safeData(source, 9, 18)))
        def second = stage.execute(request(source, 9, 18, safeData(source, 9, 18)))

        then:
        first.leakCheck() == second.leakCheck()
        first.leakCheck().status() == LeakCheckStatus.NOT_REPORTED
    }

    private static final String FAKE_FLAGS = '''#!/bin/sh
for argument in "$@"; do
    case "$argument" in
        *sanitize*) echo "fake-clang: error: unsupported option '-fsanitize=address' for target 'x86_64-unknown-linux-gnu'" >&2; exit 1 ;;
    esac
done
exec /usr/bin/clang "$@"
'''

    private static final String FAKE_RUNTIME = '''#!/bin/sh
syntax=0
for argument in "$@"; do
    [ "$argument" = "-fsyntax-only" ] && syntax=1
done
if [ "$syntax" = "0" ]; then
    echo "/usr/bin/ld: cannot find -lclang_rt.asan-x86_64: No such file or directory" >&2
    echo "clang: error: linker command failed with exit code 1 (use -v to see invocation)" >&2
    exit 1
fi
exec /usr/bin/clang "$@"
'''

    private static final String FAKE_LINKER = '''#!/bin/sh
syntax=0
for argument in "$@"; do
    [ "$argument" = "-fsyntax-only" ] && syntax=1
done
if [ "$syntax" = "0" ]; then
    echo "/usr/bin/ld: cannot find crt1.o: No such file or directory" >&2
    echo "collect2: error: ld returned 1 exit status" >&2
    exit 1
fi
exec /usr/bin/clang "$@"
'''

    private static final String CONTROL_PROGRAM_COMPILER = '''#!/bin/sh
output=""
previous=""
for argument in "$@"; do
    [ "$previous" = "-o" ] && output="$argument"
    previous="$argument"
done
case "$output" in
    *leak-check-control)
        printf '@PROGRAM@\n' > "$output"
        chmod +x "$output"
        exit 0 ;;
esac
exec /usr/bin/clang "$@"
'''

    private static String controlProgram(String body, String interpreter = '#!/bin/sh') {
        CONTROL_PROGRAM_COMPILER.replace('@PROGRAM@', (interpreter + '\n' + body).replace("'", "'\\''"))
    }

    private static final String COUNTING_COMPILER = '''#!/bin/sh
for argument in "$@"; do
    case "$argument" in
        *leak-check-control.c) echo probe >> '@COUNT@' ;;
    esac
done
exec /usr/bin/clang "$@"
'''

    private String script(String text) {
        def file = Files.writeString(temp.resolve("fake-clang-" + UUID.randomUUID()), text)
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
        file.toString()
    }

    private static ExecutableTestConfiguration stageConfiguration() {
        stageConfiguration("/usr/bin/clang")
    }

    private static ExecutableTestConfiguration stageConfiguration(String compiler) {
        new ExecutableTestConfiguration(compiler, Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(5), 4 * 1024 * 1024, 512 * 1024 * 1024)
    }

    private static ExecutableStage leakStage(InputOwnership ownership) {
        new ExecutableStage(stageConfiguration(), new LeakCheckMode(true, ownership))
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
