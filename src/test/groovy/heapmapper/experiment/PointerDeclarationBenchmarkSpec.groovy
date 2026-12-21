package heapmapper.experiment

import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

class PointerDeclarationBenchmarkSpec extends Specification {

    def "a benchmark case with a #state declaration is classified as #expected"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-declare-")
        def input = directory.resolve("case.json")
        def manifest = directory.resolve("manifest.json")
        Files.writeString(input, """
            {"path": [
              {"op": "declare", "var": "x", "state": "$state"},
              {"op": "constraint", "expr": "p != NULL"}
            ]}
        """)
        Files.writeString(manifest, """
            {"name": "declaration", "cases": [
              {"id": "$state", "category": "declaration", "input": "case.json",
               "expected": "$expected"}
            ]}
        """)

        when:
        int exitCode = BenchmarkRunner.run([
            manifest.toString(),
            "--out", directory.resolve("report").toString(),
            "--iterations", "1",
            "--baseline-attempts", "0"
        ] as String[])

        then:
        exitCode == 0

        cleanup:
        if (directory != null) {
            Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }

        where:
        state           | expected
        "null"          | "safe"
        "unknown"       | "safe"
        "uninitialized" | "unsupported"
    }
}
