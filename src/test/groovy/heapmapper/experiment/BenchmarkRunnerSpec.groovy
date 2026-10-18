package heapmapper.experiment

import java.nio.file.Files

import spock.lang.Specification

class BenchmarkRunnerSpec extends Specification {

    def "synthetic oracle reproduces use after free without an earlier double free"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-uaf-")
        def input = directory.resolve("uaf.json")
        def manifest = directory.resolve("manifest.json")
        def report = directory.resolve("report")
        Files.writeString(input, '''
            {
              "structure": {
                "name": "Node",
                "fields": [
                  {"name": "key", "type": "int"},
                  {"name": "next", "type": "pointer", "target": "Node"}
                ]
              },
              "entry_pointer": "p",
              "target_function": "target_function",
              "path": [
                {"op": "constraint", "expr": "p != NULL"},
                {"op": "free", "var": "p"},
                {"op": "deref", "expr": "p.key"}
              ]
            }
        ''')
        Files.writeString(manifest, '''
            {
              "name": "uaf-regression",
              "cases": [
                {
                  "id": "uaf",
                  "category": "use-after-free",
                  "input": "uaf.json",
                  "expected": "VIOLATION",
                  "expected_diagnostic": "dereference after free",
                  "expected_nodes": 1
                }
              ]
            }
        ''')

        when:
        int exitCode = BenchmarkRunner.run([
            manifest.toString(),
            "--out", report.toString(),
            "--iterations", "1",
            "--baseline-attempts", "0"
        ] as String[])

        then:
        exitCode == 0

        cleanup:
        if (directory != null) {
            Files.walk(directory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }
    }
}
