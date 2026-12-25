package heapmapper

import heapmapper.cpg.DeclarationFacts
import heapmapper.cpg.DeclarationFacts.Status
import spock.lang.Specification

import java.nio.file.Path
import java.time.Duration

class DeclarationFactsWarningSpec extends Specification {

    def "a #status declaration read is #reported on stderr"() {
        expect:
        AnalyzeSourceCommand.declarationFactsWarning(
                new DeclarationFacts(status, "Clang AST: clang", "diagnostic text", Duration.ZERO, []),
                Path.of("src/example.c")) == warning

        where:
        status          | reported      | warning
        Status.AVAILABLE    | "not reported" | null
        Status.UNAVAILABLE  | "not reported" | null
        Status.COMPILE_ERROR | "reported"    | "example.c: COMPILE_ERROR: diagnostic text"
        Status.LAUNCH_ERROR  | "reported"    | "example.c: LAUNCH_ERROR: diagnostic text"
        Status.TIMEOUT       | "reported"    | "example.c: TIMEOUT: diagnostic text"
        Status.OUTPUT_LIMIT  | "reported"    | "example.c: OUTPUT_LIMIT: diagnostic text"
        Status.INVALID_AST   | "reported"    | "example.c: INVALID_AST: diagnostic text"
        Status.UNSUPPORTED_AST | "reported"  | "example.c: UNSUPPORTED_AST: diagnostic text"
    }
}
