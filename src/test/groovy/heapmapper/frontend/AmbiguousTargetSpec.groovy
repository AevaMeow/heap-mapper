package heapmapper.frontend

import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import spock.lang.Requires
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

@Requires({ System.getProperty("heapmapper.joern.cli") != null })
class AmbiguousTargetSpec extends Specification {

    private static final Path CHAIN = Path.of("examples/source/guarded_chain.c").toAbsolutePath()
    private static final Path CELL = Path.of("examples/source/guarded_cell.c").toAbsolutePath()

    def "#file@#line:#column: unsupported=#unsupported, success=#success"() {
        given:
        def frontend = new JoernSourceFrontend(Path.of(System.getProperty("heapmapper.joern.cli")))

        when:
        def result
        def failure
        try (def session = frontend.openSession(source)) {
            try {
                result = session.analyze(source, target(function, source, line, column))
            } catch (IOException error) {
                failure = error
            }
        }

        then:
        if (unsupported) {
            result instanceof SourceAnalysisResult.Unsupported
            def refused = (SourceAnalysisResult.Unsupported) result
            refused.reasonCode() == "AMBIGUOUS_TARGET"
            refused.reason() == "ambiguous target at ${source}:${line}:${column}: 2 call expressions"
            failure == null
        } else if (success) {
            result instanceof SourceAnalysisResult.Success
            ((SourceAnalysisResult.Success) result).slice().target().point().function() == function
        } else {
            result == null
            failure.message.contains("joern export failed with exit code 1")
            failure.message.contains("no call expression at")
        }

        where:
        file              | function        | source | line | column | unsupported | success
        "guarded_chain.c" | "inspect_chain" | CHAIN  | 17   | 9      | true        | false
        "guarded_chain.c" | "inspect_chain" | CHAIN  | 20   | 18     | false       | true
        "guarded_chain.c" | "inspect_chain" | CHAIN  | 13   | 20     | false       | true
        "guarded_cell.c"  | "inspect_guarded" | CELL | 13   | 9      | true        | false
        "guarded_cell.c"  | "inspect_guarded" | CELL | 16   | 9      | true        | false
        "guarded_cell.c"  | "inspect_guarded" | CELL | 19   | 18     | false       | true
        "guarded_chain.c" | "inspect_chain" | CHAIN  | 11   | 1      | false       | false
    }

    def "the batch reports the ambiguous targets as unsupported, not as technical failures, and keeps the supported ones"() {
        given:
        def frontend = new JoernSourceFrontend(Path.of(System.getProperty("heapmapper.joern.cli")))

        when:
        def entries
        try (def session = frontend.openSession(CELL)) {
            def targets = session.discover().candidates().collect { it.target() }
            entries = new SourceTargetBatchOrchestrator(session::declarationFacts)
                    .process(session.analyzeAll(targets)).entries()
        }

        then:
        entries*.status() == [SourceTargetBatchResult.Status.UNSUPPORTED,
                              SourceTargetBatchResult.Status.UNSUPPORTED,
                              SourceTargetBatchResult.Status.GENERATED]
        entries.findAll { it.status() == SourceTargetBatchResult.Status.UNSUPPORTED }*.reasonCode() == ["AMBIGUOUS_TARGET"] * 2
        entries.findAll { it.status() == SourceTargetBatchResult.Status.UNSUPPORTED }*.lastSuccessfulStage() ==
                [SourceTargetBatchResult.Stage.NONE] * 2
        entries.findAll { it.status() == SourceTargetBatchResult.Status.UNSUPPORTED }*.failedStage() ==
                [SourceTargetBatchResult.Stage.SLICE_EXPORT] * 2
        entries.findAll { it.status() == SourceTargetBatchResult.Status.UNSUPPORTED }*.artifacts()*.slice().every { it == null }
        entries.findAll { it.status() == SourceTargetBatchResult.Status.UNSUPPORTED }*.diagnostic().every {
            it.startsWith("ambiguous target at ") && it.endsWith(": 2 call expressions")
        }
        entries.find { it.status() == SourceTargetBatchResult.Status.GENERATED }.target().location().line() == 19
    }

    private static TargetPoint target(String function, Path source, int line, int column) {
        new TargetPoint(function, new SourceLocation(source.toString(), line, column))
    }
}
