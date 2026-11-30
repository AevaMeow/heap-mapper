package heapmapper

import com.fasterxml.jackson.databind.ObjectMapper

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

import spock.lang.Requires
import spock.lang.Specification

class MainSpec extends Specification {

    def "analyze-source uses one Joern session in #expectedMode mode"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-source-cli-")
        def source = directory.resolve("input.c")
        def cli = directory.resolve("joern-cli")
        def parseInvocations = directory.resolve("parse-invocations.log")
        def exportInvocations = directory.resolve("export-invocations.log")
        Files.writeString(source, "void inspect(void *root) { (void) root; }\n")
        Files.createDirectory(cli)
        executable(cli.resolve("joern-parse"), """#!/bin/sh
            set -eu
            output=""
            printf 'parse\\n' >> '${parseInvocations}'
            while [ "\$#" -gt 0 ]; do
              if [ "\$1" = "--output" ]; then
                shift
                output="\$1"
              fi
              shift
            done
            printf 'fake cpg\\n' > "\$output"
        """.stripIndent())
        executable(cli.resolve("joern"), """#!/bin/sh
            set -eu
            output=""
            script=""
            for argument in "\$@"; do
              case "\$argument" in
                *.sc) script="\$argument" ;;
                outputFile=*) output="\${argument#outputFile=}" ;;
              esac
            done
            printf '%s\\n' "\$script" >> '${exportInvocations}'
            case "\$script" in
              *discover-operation-candidates.sc)
                printf '{"schema_version":1,"candidates":[{"kind":"FIELD_READ","function":"inspect","location":{"file":"${source}","line":1,"column":5},"code":"root->value","base_symbol":"root","field_name":"value"}]}\\n' > "\$output" ;;
              *export-cpg-slice.sc)
                printf '{}\\n' > "\$output" ;;
              *) exit 91 ;;
            esac
        """.stripIndent())
        when:
        def arguments = [
            "analyze-source", source.toString(), "--joern-cli", cli.toString()
        ]
        if (execute) arguments << "--execute"
        def result = captureRun(arguments)
        def report = new ObjectMapper().readTree(result.stdout)

        then:
        result.exitCode == 0
        result.stdout.readLines().size() == 1
        result.stderr.isEmpty()
        report.path("command").asText() == "analyze-source"
        report.path("source").asText() == source.toAbsolutePath().normalize().toString()
        report.path("mode").asText() == expectedMode
        report.path("discovered_candidates").asInt() == 1
        report.path("targets").size() == 1
        report.path("targets")[0].path("kind").asText() == "FIELD_READ"
        report.path("targets")[0].path("line").asInt() == 1
        report.path("targets")[0].path("preparation").path("status").asText() ==
            "TECHNICAL_FAILURE"
        execute
            ? report.path("targets")[0].path("execution").path("status").asText() == "SKIPPED"
            : report.path("targets")[0].path("execution").isNull()
        report.path("timings").path("exports").collect {
            it.path("kind").asText()
        } == ["DISCOVERY", "TARGET_SLICE"]
        Files.readAllLines(parseInvocations) == ["parse"]
        Files.readAllLines(exportInvocations).size() == 2

        cleanup:
        if (directory != null) {
            Files.walk(directory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }

        where:
        execute | expectedMode
        false   | "GENERATE_ONLY"
        true    | "GENERATE_AND_EXECUTE"
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null &&
        Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "analyze-source emits stable unique JSON targets with real Joern"() {
        given:
        def source = Path.of("examples/source/uaf_cell.c").toAbsolutePath().normalize()
        def joern = Path.of(System.getProperty("heapmapper.joern.cli"))

        when:
        def generated = captureRun([
            "analyze-source", source.toString(), "--joern-cli", joern.toString()
        ])
        def executed = captureRun([
            "analyze-source", source.toString(), "--joern-cli", joern.toString(), "--execute"
        ])
        def mapper = new ObjectMapper()
        def generatedReport = mapper.readTree(generated.stdout)
        def executedReport = mapper.readTree(executed.stdout)
        def generatedTargets = targetIdentities(generatedReport)
        def executedTargets = targetIdentities(executedReport)

        then: "stdout is one JSON document and diagnostics do not leak into it"
        generated.exitCode == 0
        executed.exitCode == 0
        generated.stdout.readLines().size() == 1
        executed.stdout.readLines().size() == 1
        generated.stderr.isEmpty()
        executed.stderr.isEmpty()

        and: "both modes preserve discovery order without duplicate targets"
        generatedReport.path("mode").asText() == "GENERATE_ONLY"
        executedReport.path("mode").asText() == "GENERATE_AND_EXECUTE"
        generatedReport.path("discovered_candidates").asInt() == 4
        executedReport.path("discovered_candidates").asInt() == 4
        generatedTargets == [
            ["FIELD_READ", "inspect", source.toString(), 14, 20],
            ["FIELD_READ", "inspect", source.toString(), 19, 9],
            ["FREE", "inspect", source.toString(), 22, 5],
            ["FIELD_READ", "inspect", source.toString(), 24, 18]
        ]
        executedTargets == generatedTargets
        generatedTargets.toSet().size() == generatedTargets.size()
        executedTargets.toSet().size() == executedTargets.size()

        and: "generation and execution results remain target-local"
        generatedReport.path("targets").collect {
            it.path("preparation").path("status").asText()
        } == ["GENERATED", "TECHNICAL_FAILURE", "GENERATED", "GENERATED"]
        generatedReport.path("targets").every { it.path("execution").isNull() }
        executedReport.path("targets").collect {
            it.path("preparation").path("status").asText()
        } == ["GENERATED", "TECHNICAL_FAILURE", "GENERATED", "GENERATED"]
        executedReport.path("targets").collect {
            it.path("execution").path("status").asText()
        } == ["UNSUPPORTED", "SKIPPED", "EXECUTED", "EXECUTED"]
    }

    def "builds and runs an executable test with the target function"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-main-")
        def json = directory.resolve("path.json")
        def target = directory.resolve("target.c")
        def harness = directory.resolve("harness.c")
        def executable = directory.resolve("ready-test")
        Files.writeString(json, '''
            {
              "structure": {
                "name": "Node",
                "fields": [
                  {"name": "key", "type": "int"},
                  {"name": "next", "type": "pointer", "target": "Node"}
                ]
              },
              "entry_pointer": "head",
              "target_function": "inspect",
              "path": [
                {"op": "constraint", "expr": "head != NULL"},
                {"op": "constraint", "expr": "head.key == 7"}
              ]
            }
        ''')
        Files.writeString(target, '''
            #include <stdlib.h>

            typedef struct Node {
                int key;
                struct Node *next;
            } Node;

            void inspect(Node *head) {
                if (head == NULL || head->key != 7) {
                    abort();
                }
            }
        ''')

        when:
        int exitCode = Main.run([
            json.toString(),
            "--out", harness.toString(),
            "--target-source", target.toString(),
            "--executable", executable.toString(),
            "--run"
        ] as String[])

        then:
        exitCode == 0
        Files.isRegularFile(harness)
        Files.isExecutable(executable)

        cleanup:
        if (directory != null) {
            Files.walk(directory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }
    }

    def "requires a target source before running a test"() {
        expect:
        Main.run(["path.json", "--run"] as String[]) == 2
    }

    def "rejects invalid analyze-source arguments: #description"() {
        when:
        def result = captureRun(arguments)

        then:
        result.exitCode == 2
        result.stdout.isEmpty()
        result.stderr.startsWith("heap-mapper: ")
        result.stderr.contains(message)

        where:
        description             | arguments                                                   | message
        "missing source"        | ["analyze-source"]                                          | "requires a C source file"
        "unknown option"        | ["analyze-source", "input.c", "--unknown"]                 | "unknown analyze-source option"
        "missing option value"  | ["analyze-source", "input.c", "--joern-cli"]               | "missing value for --joern-cli"
        "multiple source files" | ["analyze-source", "input.c", "another.c", "--joern-cli"] | "accepts exactly one source file"
    }

    def "reports unavailable analyze-source files only on stderr"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-source-errors-")
        def source = directory.resolve("input.c")
        def missingSource = directory.resolve("missing.c")
        def cli = directory.resolve("joern-cli")
        def missingCli = directory.resolve("missing-joern-cli")
        Files.writeString(source, "void inspect(void *root) { (void) root; }\n")
        Files.createDirectory(cli)
        executable(cli.resolve("joern-parse"), "#!/bin/sh\nexit 0\n")
        executable(cli.resolve("joern"), "#!/bin/sh\nexit 0\n")

        when:
        def unavailableSource = captureRun([
            "analyze-source", missingSource.toString(), "--joern-cli", cli.toString()
        ])
        def unavailableJoern = captureRun([
            "analyze-source", source.toString(), "--joern-cli", missingCli.toString()
        ])

        then:
        unavailableSource.exitCode == 2
        unavailableSource.stdout.isEmpty()
        unavailableSource.stderr.contains("source file does not exist: ${missingSource}")
        unavailableJoern.exitCode == 2
        unavailableJoern.stdout.isEmpty()
        unavailableJoern.stderr.contains(
            "Joern CLI directory must contain executable joern-parse and joern: ${missingCli}")

        cleanup:
        if (directory != null) {
            Files.walk(directory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }
    }

    private static void executable(Path path, String contents) {
        Files.writeString(path, contents)
        assert path.toFile().setExecutable(true)
    }

    private static Map<String, Object> captureRun(List<String> arguments) {
        def stdout = new ByteArrayOutputStream()
        def stderr = new ByteArrayOutputStream()
        def previousOut = System.out
        def previousErr = System.err
        int exitCode
        try {
            System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8))
            System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8))
            exitCode = Main.run(arguments as String[])
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        return [
            exitCode: exitCode,
            stdout: stdout.toString(StandardCharsets.UTF_8),
            stderr: stderr.toString(StandardCharsets.UTF_8)
        ]
    }

    private static List<List<Object>> targetIdentities(def report) {
        return report.path("targets").collect {
            [
                it.path("kind").asText(),
                it.path("function").asText(),
                it.path("file").asText(),
                it.path("line").asInt(),
                it.path("column").asInt()
            ]
        }
    }
}
