package heapmapper.pipeline

import heapmapper.cpg.CpgEdge
import heapmapper.cpg.DeclarationFacts
import heapmapper.cpg.DeclarationFacts.Declaration
import heapmapper.cpg.DeclarationFacts.Kind
import heapmapper.cpg.DeclarationFacts.Storage
import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgMethod
import heapmapper.cpg.CpgNode
import heapmapper.cpg.CpgSlice
import heapmapper.cpg.CpgTarget
import heapmapper.cpg.CpgTypeDecl
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.CpgPathExtractor
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.extractor.CpgToPathTranslator
import heapmapper.extractor.EntryPointerSymbolResolver
import heapmapper.execution.ExecutableTestRequest
import heapmapper.execution.ExecutableTestResult
import heapmapper.execution.ControlArtifactExport
import heapmapper.SourceDigest
import heapmapper.frontend.JoernSliceBatchResult
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import spock.lang.Specification
import spock.lang.TempDir

import java.io.IOException
import java.nio.file.Path
import java.time.Duration

import static heapmapper.cpg.CpgEdge.BranchPolarity.TRUE
import static heapmapper.pipeline.SourceTargetBatchResult.Stage
import static heapmapper.pipeline.SourceTargetBatchResult.Status

class SourceTargetBatchOrchestratorSpec extends Specification {

    @TempDir Path temp

    def 'a generated control graph is on disk before the executor returns #outcome'() {
        given:
        def slice = supportedSlice(12)
        def batchResult = orchestrator.process(batch(success(slice)))
        def point = slice.target().point()
        def export = new ControlArtifactExport(temp, 'unused-by-graph', [point])
        def response = new ExecutableTestResult(outcome, false, exitCode, null, false, 'fixture', '', '')
        def graph = temp.resolve('targets/target-001/test-data.json')
        def observed = []
        def executor = { ExecutableTestRequest request ->
            observed << [SourceDigest.sha256(graph), request.testData().is(batchResult.entries()[0].artifacts().generatedTestData())]
            response
        } as SourceTargetExecutionOrchestrator.Executor

        when:
        batchResult.entries().each(export::recordPreparation)
        def execution = new SourceTargetExecutionOrchestrator(executor).process(batchResult).entries()[0]

        then:
        execution.execution() == response
        export.status(point).status == 'GRAPH_ONLY'
        observed == [[export.status(point).test_data_sha256, true]]
        SourceDigest.sha256(graph) == observed[0][0]

        where:
        outcome                                            | exitCode
        ExecutableTestResult.Status.TARGET_NOT_REACHED     | 0
        ExecutableTestResult.Status.NO_EXPECTED_DIAGNOSTIC | 9
        ExecutableTestResult.Status.COMPILE_ERROR          | 1
        ExecutableTestResult.Status.TIMEOUT                | null
    }

    private static final String FILE =
        Path.of("batch-pipeline.c").toAbsolutePath().normalize().toString()
    private static final String TYPE = "type:Cell"
    private static final CpgNode.Symbol P =
        new CpgNode.Symbol("symbol:p", "parameter:p", "p", TYPE, 1)

    private final SourceTargetBatchOrchestrator orchestrator =
        new SourceTargetBatchOrchestrator()

    def "generates test data for one successful target"() {
        given:
        def slice = supportedSlice(12)

        when:
        def result = orchestrator.process(batch(success(slice))).entries().first()

        then:
        result.target() == slice.target().point()
        result.status() == Status.GENERATED
        result.lastSuccessfulStage() == Stage.GENERATION
        result.failedStage() == null
        result.reasonCode() == null
        result.artifacts().complete()
        result.artifacts().generatedTestData().objects()*.id() == ["object_1"]
        result.artifacts().mappingResult().status() == ResultStatus.SAFE
        result.generatedStructureSize() ==
            new SourceTargetBatchResult.GeneratedStructureSize(1, 1, 1)
        !result.processingTime().negative
    }

    def "uses the only referenced root when a method has multiple pointer parameters"() {
        given:
        def slice = multiplePointerSlice(12)

        when:
        def result = orchestrator.process(batch(success(slice))).entries().first()

        then:
        result.status() == Status.GENERATED
        result.artifacts().entryPointer().parameter().id() == "parameter:root"
        result.artifacts().entryPointer().symbol().name() == "root"
        result.artifacts().generatedTestData().rootVariable() == "root"
    }

    def "generates independent data for two successful targets"() {
        given:
        def first = supportedSlice(12)
        def second = supportedSlice(22)

        when:
        def results = orchestrator.process(batch(success(first), success(second))).entries()

        then:
        results*.target() == [first.target().point(), second.target().point()]
        results*.status() == [Status.GENERATED, Status.GENERATED]
        results*.generatedStructureSize()*.objectCount() == [1, 1]
        results*.artifacts()*.generatedTestData()*.targetFunction() == ["inspect", "inspect"]
        !results[0].artifacts().generatedTestData().is(
            results[1].artifacts().generatedTestData())
    }

    def "keeps an export failure without interrupting another target"() {
        given:
        def failed = target(17)
        def generated = supportedSlice(22)

        when:
        def results = orchestrator.process(batch(
            new JoernSliceBatchResult.Failure(failed, "EXPORT_FAILED", "Joern failed"),
            success(generated)
        )).entries()

        then:
        results*.target() == [failed, generated.target().point()]
        results*.status() == [Status.TECHNICAL_FAILURE, Status.GENERATED]
        results[0].lastSuccessfulStage() == Stage.NONE
        results[0].failedStage() == Stage.SLICE_EXPORT
        results[0].reasonCode() == "EXPORT_FAILED"
        results[0].artifacts() == SourceTargetBatchResult.Artifacts.empty()
        results[1].artifacts().complete()
    }

    def "preserves an unsupported slice result without reporting a technical failure"() {
        given:
        def requested = target(17)

        when:
        def result = orchestrator.process(batch(new JoernSliceBatchResult.Failure(
            requested,
            JoernSliceBatchResult.FailureKind.UNSUPPORTED,
            "LOOPS_UNSUPPORTED",
            "looped target path is outside the bounded subset"
        ))).entries().first()

        then:
        result.status() == Status.UNSUPPORTED
        result.failedStage() == Stage.SLICE_EXPORT
        result.reasonCode() == "LOOPS_UNSUPPORTED"
    }

    def "isolates an unsupported translation from a successful target"() {
        given:
        def unsupported = translationFailureSlice(12)
        def generated = supportedSlice(22)

        when:
        def results = orchestrator.process(batch(
            success(unsupported), success(generated))).entries()

        then:
        results*.status() == [Status.UNSUPPORTED, Status.GENERATED]
        results[0].lastSuccessfulStage() == Stage.ENTRY_POINTER_RESOLUTION
        results[0].failedStage() == Stage.TRANSLATION
        results[0].reasonCode() == "UNSUPPORTED_EXPRESSION"
        results[0].artifacts().entryPointer().symbolId() == P.id()
        results[0].artifacts().translatedPath() == null
        results[1].artifacts().complete()
    }

    def "classifies an unrepresentable backend symbol name as unsupported"() {
        given:
        def unsupported = reservedEntryNameSlice(12)

        when:
        def result = orchestrator.process(batch(success(unsupported))).entries().first()

        then:
        result.status() == Status.UNSUPPORTED
        result.failedStage() == Stage.TRANSLATION
        result.reasonCode() == "UNRESOLVED_SYMBOL"
    }

    def "reports ambiguous entry symbol as a technical resolution failure"() {
        given:
        def ambiguous = ambiguousEntrySlice(12)

        when:
        def result = orchestrator.process(batch(success(ambiguous))).entries().first()

        then:
        result.status() == Status.TECHNICAL_FAILURE
        result.lastSuccessfulStage() == Stage.PATH_EXTRACTION
        result.failedStage() == Stage.ENTRY_POINTER_RESOLUTION
        result.reasonCode() == "AMBIGUOUS_ENTRY_SYMBOL"
        result.artifacts().extractedPath() != null
        result.artifacts().entryPointer() == null
    }

    def "isolates one generation failure and continues remaining targets"() {
        given:
        def first = supportedSlice(12)
        def unsatisfiable = unsatisfiableSlice(22)
        def third = supportedSlice(32)

        when:
        def results = orchestrator.process(batch(
            success(first), success(unsatisfiable), success(third))).entries()

        then:
        results*.status() == [Status.GENERATED, Status.UNSAT, Status.GENERATED]
        results[1].lastSuccessfulStage() == Stage.TRANSLATION
        results[1].failedStage() == Stage.GENERATION
        results[1].reasonCode() == "INFEASIBLE_PATH"
        results[1].artifacts().translatedPath() != null
        results[1].artifacts().generatedTestData() == null
        results[2].artifacts().complete()
    }

    def "preserves the stable order supplied by the slice batch"() {
        given:
        def line30 = supportedSlice(30)
        def line10 = supportedSlice(10)
        def line20 = supportedSlice(20)

        expect:
        orchestrator.process(batch(
            success(line30), success(line10), success(line20)
        )).entries()*.target()*.location()*.line() == [30, 10, 20]
    }

    def "preserves a relative requested target while processing the resolved slice target"() {
        given:
        def slice = supportedSlice(12)
        def requested = new TargetPoint(
            "inspect", new SourceLocation("batch-pipeline.c", 12, 1))

        when:
        def result = orchestrator.process(batch(
            new JoernSliceBatchResult.Success(requested, slice))).entries().first()

        then:
        result.target() == requested
        result.status() == Status.GENERATED
        result.artifacts().extractedPath().target() == slice.target().point()
    }

    def "executes generated targets independently and preserves preparation order"() {
        given:
        def first = supportedSlice(12)
        def second = supportedSlice(22)
        def prepared = orchestrator.process(batch(success(first), success(second)))
        def requests = []
        def responses = [
            execution(ExecutableTestResult.Status.TARGET_REACHED, true, null, true),
            execution(ExecutableTestResult.Status.TARGET_ASAN_ERROR, true,
                ViolationKind.USE_AFTER_FREE, true)
        ]
        def executor = { request ->
            requests << request
            responses.removeFirst()
        } as SourceTargetExecutionOrchestrator.Executor

        when:
        def results = new SourceTargetExecutionOrchestrator(executor)
            .process(prepared).entries()

        then:
        results*.target() == prepared.entries()*.target()
        results*.targetId() == ["node:target:12", "node:target:22"]
        results*.preparationStatus() == [Status.GENERATED, Status.GENERATED]
        results*.status() == [
            SourceTargetExecutionResult.Status.EXECUTED,
            SourceTargetExecutionResult.Status.EXECUTED
        ]
        results*.compilationStatus().unique() == [
            SourceTargetExecutionResult.CompilationStatus.SUCCEEDED]
        results*.runStatus().unique() == [SourceTargetExecutionResult.RunStatus.COMPLETED]
        results*.targetReachStatus().unique() == [
            SourceTargetExecutionResult.TargetReachStatus.REACHED]
        results*.pathVerificationStatus().unique() == [
            SourceTargetExecutionResult.PathVerificationStatus.PATH_NOT_VERIFIED]
        results*.sanitizerStatus() == [
            SourceTargetExecutionResult.SanitizerStatus.NOT_REPORTED,
            SourceTargetExecutionResult.SanitizerStatus.REPORTED
        ]
        results*.diagnosticCorrelation() == [
            SourceTargetExecutionResult.DiagnosticCorrelation.NO_DIAGNOSTIC,
            SourceTargetExecutionResult.DiagnosticCorrelation.MATCHED_TARGET
        ]
        results*.generatedObjectCount() == [1, 1]
        requests*.source()*.toString() == [FILE, FILE]
        requests*.slice() == [first, second]
        results.every { !it.executionTime().negative && !it.processingTime().negative }
    }

    def "skips failed preparation results and reports their original reasons"() {
        given:
        def generated = supportedSlice(42)
        def exportFailure = target(32)
        def prepared = orchestrator.process(batch(
            success(unsatisfiableSlice(12)),
            success(translationFailureSlice(22)),
            new JoernSliceBatchResult.Failure(
                exportFailure, "EXPORT_FAILED", "Joern failed"),
            success(generated)
        ))
        def requests = []
        def executor = { request ->
            requests << request
            execution(ExecutableTestResult.Status.TARGET_REACHED, true, null, true)
        } as SourceTargetExecutionOrchestrator.Executor

        when:
        def results = new SourceTargetExecutionOrchestrator(executor)
            .process(prepared).entries()

        then:
        results*.preparationStatus() == [
            Status.UNSAT, Status.UNSUPPORTED, Status.TECHNICAL_FAILURE, Status.GENERATED
        ]
        results*.status() == [
            SourceTargetExecutionResult.Status.SKIPPED,
            SourceTargetExecutionResult.Status.SKIPPED,
            SourceTargetExecutionResult.Status.SKIPPED,
            SourceTargetExecutionResult.Status.EXECUTED
        ]
        results[0..2].every {
            it.execution() == null &&
                it.compilationStatus() ==
                    SourceTargetExecutionResult.CompilationStatus.NOT_ATTEMPTED &&
                it.runStatus() == SourceTargetExecutionResult.RunStatus.NOT_ATTEMPTED &&
                it.pathVerificationStatus() ==
                    SourceTargetExecutionResult.PathVerificationStatus.NOT_ATTEMPTED &&
                it.executionTime() == Duration.ZERO
        }
        results[0..2]*.diagnostic() == prepared.entries()[0..2]*.diagnostic()
        requests.size() == 1
        requests.first().slice() == generated
    }

    def "continues after one executable-stage failure"() {
        given:
        def first = supportedSlice(12)
        def second = supportedSlice(22)
        def third = supportedSlice(32)
        def prepared = orchestrator.process(batch(
            success(first), success(second), success(third)))
        int invocation = 0
        def executor = { request ->
            invocation++
            if (invocation == 1) {
                return execution(ExecutableTestResult.Status.COMPILE_ERROR)
            }
            if (invocation == 2) {
                throw new IllegalStateException("isolated executor failure")
            }
            execution(ExecutableTestResult.Status.TARGET_REACHED, true, null, true)
        } as SourceTargetExecutionOrchestrator.Executor

        when:
        def results = new SourceTargetExecutionOrchestrator(executor)
            .process(prepared).entries()

        then:
        invocation == 3
        results*.status() == [
            SourceTargetExecutionResult.Status.TECHNICAL_FAILURE,
            SourceTargetExecutionResult.Status.TECHNICAL_FAILURE,
            SourceTargetExecutionResult.Status.EXECUTED
        ]
        results*.compilationStatus() == [
            SourceTargetExecutionResult.CompilationStatus.FAILED,
            SourceTargetExecutionResult.CompilationStatus.UNKNOWN,
            SourceTargetExecutionResult.CompilationStatus.SUCCEEDED
        ]
        results*.runStatus() == [
            SourceTargetExecutionResult.RunStatus.NOT_ATTEMPTED,
            SourceTargetExecutionResult.RunStatus.UNKNOWN,
            SourceTargetExecutionResult.RunStatus.COMPLETED
        ]
        results[1].execution().status() == ExecutableTestResult.Status.TEST_FAILURE
        results[1].diagnostic().contains("isolated executor failure")
        results[2].pathVerificationStatus() ==
            SourceTargetExecutionResult.PathVerificationStatus.PATH_NOT_VERIFIED
        results[2].sanitizerStatus() ==
            SourceTargetExecutionResult.SanitizerStatus.NOT_REPORTED
    }

    def "continues after one executable request creation failure"() {
        given:
        def prepared = orchestrator.process(batch(
            success(supportedSlice(12)),
            success(supportedSlice(22)),
            success(supportedSlice(32))))
        def executedTargets = []
        def executor = { request ->
            executedTargets << request.slice().target().point().location().line()
            execution(ExecutableTestResult.Status.TARGET_REACHED, true, null, true)
        } as SourceTargetExecutionOrchestrator.Executor
        def requestFactory = { preparation ->
            if (preparation.target().location().line() == 22) {
                throw new IllegalArgumentException("invalid generated execution data")
            }
            def slice = preparation.artifacts().slice()
            new ExecutableTestRequest(
                Path.of(slice.target().point().location().file()),
                slice,
                preparation.artifacts().generatedTestData())
        } as SourceTargetExecutionOrchestrator.RequestFactory

        when:
        def results = new SourceTargetExecutionOrchestrator(executor, requestFactory)
            .process(prepared).entries()

        then:
        executedTargets == [12, 32]
        results*.status() == [
            SourceTargetExecutionResult.Status.EXECUTED,
            SourceTargetExecutionResult.Status.TECHNICAL_FAILURE,
            SourceTargetExecutionResult.Status.EXECUTED
        ]
        results[1].execution().status() == ExecutableTestResult.Status.TEST_FAILURE
        results[1].diagnostic().contains("executable request creation failed")
        results[1].diagnostic().contains("invalid generated execution data")
        results[2].targetReachStatus() ==
            SourceTargetExecutionResult.TargetReachStatus.REACHED
    }

    def "matches the existing manual single-target generation chain"() {
        given:
        def slice = supportedSlice(12)
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice)
        def entry = new EntryPointerSymbolResolver().resolve(slice, extracted)
        def translated = new CpgToPathTranslator().translate(
            extracted, structure, entry.symbolId())
        TestDataGenerationResult.Success manual =
            new GeneratedTestDataGenerator().generate(translated)

        when:
        def batched = orchestrator.process(batch(success(slice))).entries().first()

        then:
        batched.status() == Status.GENERATED
        batched.artifacts().structure() == structure
        batched.artifacts().extractedPath() == extracted
        batched.artifacts().entryPointer() == entry
        batched.artifacts().translatedPath() == translated
        batched.artifacts().generatedTestData() == manual.testData()
        batched.artifacts().mappingResult().env() == manual.mapping().env()
        batched.artifacts().mappingResult().status() == manual.mapping().status()
    }

    def "maps the generation outcome #generation to the pipeline status #expected"() {
        expect:
        SourceTargetBatchOrchestrator.status(generation) == expected

        where:
        generation                                                | expected
        TestDataGenerationResult.Status.UNSAT                     | Status.UNSAT
        TestDataGenerationResult.Status.UNSUPPORTED_SEMANTICS     | Status.UNSUPPORTED
        TestDataGenerationResult.Status.MISSING_WITNESS           | Status.UNSUPPORTED
        TestDataGenerationResult.Status.INCOMPLETE_INITIAL_STATE  | Status.UNSUPPORTED
        TestDataGenerationResult.Status.INVALID_WITNESS           | Status.TECHNICAL_FAILURE
    }

    def "SUCCESS is not a generation failure outcome"() {
        when:
        SourceTargetBatchOrchestrator.status(TestDataGenerationResult.Status.SUCCESS)

        then:
        thrown(IllegalStateException)
    }

    def "a witness that cannot reach the target is insufficient input information, not a technical failure"() {
        given:
        def slice = earlyViolationSlice(12)

        when:
        def result = orchestrator.process(batch(success(slice))).entries().first()

        then:
        result.status() == Status.UNSUPPORTED
        result.lastSuccessfulStage() == Stage.TRANSLATION
        result.failedStage() == Stage.GENERATION
        result.reasonCode() == "INCOMPLETE_INITIAL_STATE"
        result.diagnostic().contains("terminates before the selected target operation")
        result.artifacts().complete() == false
    }

    def "a NULL-initialized local pointer read at once is #status with declaration facts #description"() {
        given:
        def slice = nullInitializedLocalSlice(12)
        def facts = storage == null ? DeclarationFacts.NONE
                : new DeclarationFacts(DeclarationFacts.Status.AVAILABLE, "test", "", Duration.ZERO,
                        [new Declaration("inspect", Kind.LOCAL, "x", "Cell *", storage, true, 9, 5, 9, 5)])
        def source = { Path file -> facts } as DeclarationFactsSource

        when:
        def result = new SourceTargetBatchOrchestrator(source).process(batch(success(slice)))
                .entries().first()

        then:
        result.status() == Status.valueOf(status)
        result.reasonCode() == reason
        fragment == null || result.diagnostic().contains(fragment)
        result.lastSuccessfulStage() == (reason == null ? Stage.GENERATION : Stage.ENTRY_POINTER_RESOLUTION)

        where:
        description               | storage           | status        | reason                          | fragment
        "of automatic storage"    | Storage.AUTOMATIC | "GENERATED"   | null                            | null
        "of static storage"       | Storage.STATIC    | "UNSUPPORTED" | "UNDETERMINED_DECLARATION_STATE" | "is a static local and is read before a statement assignment"
        "that are not available"  | null              | "UNSUPPORTED" | "UNDETERMINED_DECLARATION_STATE" | "the slice does not show whether it has static storage"
    }

    def "a declaration facts source that fails is a technical failure with its cause kept"() {
        given:
        def slice = nullInitializedLocalSlice(12)
        def source = { Path file -> throw new IOException("facts directory is not readable") } as DeclarationFactsSource

        when:
        def result = new SourceTargetBatchOrchestrator(source).process(batch(success(slice)))
                .entries().first()

        then:
        result.status() == Status.TECHNICAL_FAILURE
        result.lastSuccessfulStage() == Stage.STRUCTURE_EXTRACTION
        result.failedStage() == Stage.PATH_EXTRACTION
        result.reasonCode() == "UNEXPECTED_EXCEPTION"
        result.diagnostic().contains("declaration facts could not be read: facts directory is not readable")
    }

    def "rejects a result whose stage does not match its artifact prefix"() {
        when:
        new SourceTargetBatchResult.TargetResult(
            target(12),
            Status.UNSUPPORTED,
            Stage.TRANSLATION,
            Stage.GENERATION,
            "INFEASIBLE_PATH",
            "invalid fixture",
            SourceTargetBatchResult.Artifacts.empty(),
            Duration.ZERO,
            null)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "last successful stage does not match the artifact prefix"
    }

    private static JoernSliceBatchResult batch(JoernSliceBatchResult.Entry... entries) {
        new JoernSliceBatchResult(entries.toList())
    }

    private static JoernSliceBatchResult.Success success(CpgSlice slice) {
        new JoernSliceBatchResult.Success(slice.target().point(), slice)
    }

    private static ExecutableTestResult execution(
        ExecutableTestResult.Status status,
        boolean markerReached = false,
        ViolationKind violation = null,
        boolean expectedDiagnosticMatched = false
    ) {
        new ExecutableTestResult(
            status,
            markerReached,
            status in [ExecutableTestResult.Status.UNSUPPORTED,
                       ExecutableTestResult.Status.COMPILE_ERROR,
                       ExecutableTestResult.Status.TIMEOUT,
                       ExecutableTestResult.Status.TEST_FAILURE] ? null : 0,
            violation,
            expectedDiagnosticMatched,
            status.name(),
            "",
            "")
    }

    private static CpgSlice supportedSlice(int targetLine) {
        def guard = controlNode("node:guard:${targetLine}", targetLine - 1,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(P), new CpgExpression.NullLiteral()), [P])
        def target = targetNode("node:target:${targetLine}", targetLine, field(P, "value"), [P])
        slice(target, [guard, target], [
            cfg(guard, target, TRUE), control(guard, target, TRUE)
        ])
    }

    private static CpgSlice multiplePointerSlice(int targetLine) {
        def root = new CpgNode.Symbol(
            "symbol:root", "parameter:root", "root", TYPE, 1)
        def guard = controlNode("node:guard:${targetLine}", targetLine - 1,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(root), new CpgExpression.NullLiteral()), [root])
        def target = targetNode(
            "node:target:${targetLine}", targetLine, field(root, "value"), [root])
        slice(target, [guard, target], [
            cfg(guard, target, TRUE), control(guard, target, TRUE)
        ], [
            new CpgMethod.Parameter("parameter:unused", "unused", TYPE, 1, 0,
                new SourceLocation(FILE, 5, 14)),
            new CpgMethod.Parameter("parameter:root", "root", TYPE, 1, 1,
                new SourceLocation(FILE, 5, 28))
        ])
    }

    private static CpgSlice translationFailureSlice(int targetLine) {
        def guard = controlNode("node:guard:${targetLine}", targetLine - 1,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(P), new CpgExpression.NullLiteral()), [P])
        def target = new CpgNode(
            "node:target:${targetLine}",
            CpgNode.Kind.TARGET,
            "consume(p)",
            null,
            new SourceLocation(FILE, targetLine, 1),
            [],
            [P],
            [],
            null,
            new CpgNode.Call("consume", "consume", CpgNode.CallKind.NORMAL, [P.id()]))
        slice(target, [guard, target], [
            cfg(guard, target, TRUE), control(guard, target, TRUE)
        ])
    }

    private static CpgSlice ambiguousEntrySlice(int targetLine) {
        def duplicate = new CpgNode.Symbol(
            "symbol:p:duplicate", "parameter:p", "p", TYPE, 1)
        def guard = controlNode("node:guard:${targetLine}", targetLine - 1,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(P), new CpgExpression.NullLiteral()), [P])
        def target = targetNode(
            "node:target:${targetLine}", targetLine, field(duplicate, "value"), [duplicate])
        slice(target, [guard, target], [
            cfg(guard, target, TRUE), control(guard, target, TRUE)
        ])
    }

    private static CpgSlice reservedEntryNameSlice(int targetLine) {
        def reserved = new CpgNode.Symbol(
            "symbol:NULL", "parameter:NULL", "NULL", TYPE, 1)
        def guard = controlNode("node:guard:${targetLine}", targetLine - 1,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(reserved), new CpgExpression.NullLiteral()), [reserved])
        def target = targetNode(
            "node:target:${targetLine}", targetLine, field(reserved, "value"), [reserved])
        slice(target, [guard, target], [
            cfg(guard, target, TRUE), control(guard, target, TRUE)
        ], [
            new CpgMethod.Parameter("parameter:NULL", "NULL", TYPE, 1, 0,
                new SourceLocation(FILE, 5, 14))
        ])
    }

    private static CpgSlice earlyViolationSlice(int targetLine) {
        def guard = controlNode("node:guard:${targetLine}", targetLine - 2,
            binary(CpgExpression.BinaryOperator.EQUALS,
                ref(P), new CpgExpression.NullLiteral()), [P])
        def read = node("node:read:${targetLine}", CpgNode.Kind.FIELD_READ, targetLine - 1,
            field(P, "value"), [P])
        def target = targetNode("node:target:${targetLine}", targetLine, field(P, "next"), [P])
        slice(target, [guard, read, target], [
            cfg(guard, read, TRUE),
            cfg(read, target, CpgEdge.BranchPolarity.NONE),
            control(guard, read, TRUE),
            control(guard, target, TRUE)
        ])
    }

    private static CpgSlice unsatisfiableSlice(int targetLine) {
        def first = controlNode("node:first:${targetLine}", targetLine - 2,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(P, "value"), new CpgExpression.IntegerLiteral(1)), [P])
        def second = controlNode("node:second:${targetLine}", targetLine - 1,
            binary(CpgExpression.BinaryOperator.EQUALS,
                field(P, "value"), new CpgExpression.IntegerLiteral(2)), [P])
        def target = targetNode("node:target:${targetLine}", targetLine, field(P, "value"), [P])
        slice(target, [first, second, target], [
            cfg(first, second, TRUE),
            cfg(second, target, TRUE),
            control(first, second, TRUE),
            control(first, target, TRUE),
            control(second, target, TRUE)
        ])
    }

    private static CpgSlice nullInitializedLocalSlice(int targetLine) {
        def local = new CpgNode.Symbol("symbol:x", "node:x", "x", TYPE, 1)
        def declaration = new CpgNode("node:x", CpgNode.Kind.LOCAL, "Cell *x", null,
            new SourceLocation(FILE, targetLine - 3, 5), [local], [], [], null, null)
        def guard = controlNode("node:guard:${targetLine}", targetLine - 2,
            binary(CpgExpression.BinaryOperator.NOT_EQUALS,
                ref(P), new CpgExpression.NullLiteral()), [P])
        def initializer = new CpgNode("node:init:${targetLine}", CpgNode.Kind.ASSIGNMENT, "x = NULL",
            null, new SourceLocation(FILE, targetLine - 1, 5),
            [new CpgNode.Symbol("symbol:x", "node:x", "x", TYPE, 1,
                new SourceLocation(FILE, targetLine - 1, 11))], [], [],
            binary(CpgExpression.BinaryOperator.ASSIGN,
                new CpgExpression.SymbolRef(local.id()), new CpgExpression.NullLiteral()), null)
        def target = targetNode("node:target:${targetLine}", targetLine, field(local, "value"), [local])
        slice(target, [declaration, guard, initializer, target], [
            cfg(guard, initializer, CpgEdge.BranchPolarity.TRUE),
            cfg(initializer, target, CpgEdge.BranchPolarity.NONE),
            control(guard, target, CpgEdge.BranchPolarity.TRUE),
            new CpgEdge(initializer.id(), target.id(), CpgEdge.Kind.DATA,
                CpgEdge.BranchPolarity.NONE, local.id())
        ])
    }

    private static CpgSlice slice(
        CpgNode target,
        List<CpgNode> nodes,
        List<CpgEdge> edges
    ) {
        slice(target, nodes, edges, [
            new CpgMethod.Parameter("parameter:p", "p", TYPE, 1, 0,
                new SourceLocation(FILE, 5, 14))
        ])
    }

    private static CpgSlice slice(
        CpgNode target,
        List<CpgNode> nodes,
        List<CpgEdge> edges,
        List<CpgMethod.Parameter> parameters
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

    private static CpgTypeDecl cellType() {
        new CpgTypeDecl(TYPE, "Cell", CpgTypeDecl.Kind.STRUCT,
            new SourceLocation(FILE, 1, 1), [
                new CpgTypeDecl.Field("value", CpgTypeDecl.FieldKind.INTEGER,
                    "builtin:int", null, 0, new SourceLocation(FILE, 2, 9)),
                new CpgTypeDecl.Field("next", CpgTypeDecl.FieldKind.POINTER,
                    "${TYPE}:pointer:1", TYPE, 1, new SourceLocation(FILE, 3, 11))
            ])
    }

    private static TargetPoint target(int line) {
        new TargetPoint("inspect", new SourceLocation(FILE, line, 1))
    }

    private static CpgNode targetNode(
        String id,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> uses
    ) {
        node(id, CpgNode.Kind.TARGET, line, expression, uses)
    }

    private static CpgNode controlNode(
        String id,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> uses
    ) {
        node(id, CpgNode.Kind.CONTROL, line, expression, uses)
    }

    private static CpgNode node(
        String id,
        CpgNode.Kind kind,
        int line,
        CpgExpression expression,
        List<CpgNode.Symbol> uses
    ) {
        new CpgNode(id, kind, id, null, new SourceLocation(FILE, line, 1),
            [], uses, fields(expression), expression, null)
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
}
