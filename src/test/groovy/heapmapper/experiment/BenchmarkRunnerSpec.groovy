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

    def "a benchmark path with #description is classified #expected without a runtime check"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-lifetime-")
        def input = directory.resolve("local.json")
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
                {"op": "enter_scope"},
                {"op": "addr_of", "var": "local", "origin": "'''+origin+'''"},
                {"op": "assign", "lhs": "'''+store+'''", "rhs": "'''+value+'''"},
                '''+tail+'''
              ]
            }
        ''')
        Files.writeString(manifest, '''
            {
              "name": "lifetime-regression",
              "cases": [
                {
                  "id": "local",
                  "category": "object-lifetime",
                  "input": "local.json",
                  "expected": "'''+expected+'''"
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

        and:
        def cells = Files.readAllLines(report.resolve("results.csv"))
                .find { it.startsWith('"local"') }.replace('"', "").split(",", -1)
        cells[9] == expected
        cells[20] == runtimeSupported
        cells[28] == "true"

        cleanup:
        if (directory != null) {
            Files.walk(directory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }

        where:
        description                             | origin      | store        | value   | expected      | runtimeSupported | tail
        "an automatic object left uninitialized" | "automatic" | "x"          | "local" | "UNSUPPORTED" | ""               | '{"op": "leave_scope"}, {"op": "deref", "expr": "p.key"}'
        "a static object"                       | "static"    | "local.next" | "NULL"  | "SAFE"        | "false"          | '{"op": "deref", "expr": "local.key"}'
    }
}
