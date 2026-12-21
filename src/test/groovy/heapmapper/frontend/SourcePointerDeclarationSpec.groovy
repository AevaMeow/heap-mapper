package heapmapper.frontend

import heapmapper.pipeline.SourceTargetBatchOrchestrator
import spock.lang.Requires
import spock.lang.Specification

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
        file                   | summary                                                     | expected
        "local_reassign.c"      | "a copied field value, while a reassignment is rejected"    | ["13: GENERATED null", "15: UNSUPPORTED AMBIGUOUS_SYMBOL_DEFINITION"]
        "local_conditional.c"   | "an unordered phase or an ambiguous CFG path"                | ["11: UNSUPPORTED UNSUPPORTED_OPERATION_PHASE", "17: UNSUPPORTED AMBIGUOUS_CFG_PATH"]
        "local_null.c"          | "a path without a pointer parameter"                         | ["11: UNSUPPORTED ENTRY_POINTER_NOT_REFERENCED"]
    }
}
