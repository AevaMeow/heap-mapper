package heapmapper.frontend

import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.execution.ExecutableTestResult
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import heapmapper.pipeline.SourceTargetExecutionOrchestrator
import heapmapper.pipeline.SourceTargetExecutionResult
import spock.lang.Requires
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

@Requires({ System.getProperty("heapmapper.joern.cli") != null })
class SourcePointerDeclarationSpec extends Specification {

    def "declarations and assignments in #file reach the internal IR as #summary"() {
        given:
        def source = Path.of("examples/source/" + file).toAbsolutePath()
        def frontend = new JoernSourceFrontend(
                Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def outcomes
        try (def session = frontend.openSession(source)) {
            def targets = session.discover().candidates()*.target()
            def prepared = new SourceTargetBatchOrchestrator().process(
                    session.analyzeAll(targets))
            outcomes = prepared.entries().collect { entry ->
                entry.target().location().line() + ": " + entry.status() + " " + entry.reasonCode()
            }
        }

        then:
        outcomes == expected

        where:
        file                    | summary                                             | expected
        "local_reassign.c"      | "a copied field value and a later reassignment"     | ["13: GENERATED null", "15: GENERATED null"]
        "local_uninitialized.c" | "a declaration without an initializer"              | ["14: GENERATED null", "15: GENERATED null"]
        "local_zero.c"          | "integer zero as the null pointer constant"         | ["14: GENERATED null", "19: GENERATED null"]
        "local_conditional.c"   | "an unordered phase or an ambiguous CFG path"       | ["11: UNSUPPORTED UNSUPPORTED_OPERATION_PHASE", "17: UNSUPPORTED AMBIGUOUS_CFG_PATH"]
        "local_null.c"          | "a path without a pointer parameter"                | ["11: UNSUPPORTED ENTRY_POINTER_NOT_REFERENCED"]
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null &&
        Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "sequential assignments of a local pointer reach the target on a sanitized run"() {
        given:
        def source = Path.of("examples/source/local_reassign.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
                Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def prepared
        try (def session = frontend.openSession(source)) {
            def targets = session.discover().candidates()*.target()
            prepared = new SourceTargetBatchOrchestrator().process(session.analyzeAll(targets))
        }
        def executed = new SourceTargetExecutionOrchestrator().process(prepared).entries().find {
            it.target().location().line() == 15
        }

        then:
        executed.target() == new TargetPoint("inspect_local_reassign",
            new SourceLocation(source.toString(), 15, 11))
        executed.generatedObjectCount() == 2
        executed.preparationStatus() == SourceTargetBatchResult.Status.GENERATED
        executed.status() == SourceTargetExecutionResult.Status.EXECUTED
        executed.compilationStatus() == SourceTargetExecutionResult.CompilationStatus.SUCCEEDED
        executed.runStatus() == SourceTargetExecutionResult.RunStatus.COMPLETED
        executed.execution().status() == ExecutableTestResult.Status.TARGET_REACHED
        executed.targetReachStatus() == SourceTargetExecutionResult.TargetReachStatus.REACHED
        executed.sanitizerStatus() == SourceTargetExecutionResult.SanitizerStatus.NOT_REPORTED
        executed.diagnosticCorrelation() ==
            SourceTargetExecutionResult.DiagnosticCorrelation.NO_DIAGNOSTIC
    }
}
