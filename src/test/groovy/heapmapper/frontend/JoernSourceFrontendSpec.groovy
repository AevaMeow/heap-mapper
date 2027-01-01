package heapmapper.frontend

import heapmapper.cpg.SourceLocation
import heapmapper.cpg.OperationCandidate
import heapmapper.cpg.TargetPoint
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class JoernSourceFrontendSpec extends Specification {

    Path temporaryDirectory

    def setup() {
        temporaryDirectory = Files.createTempDirectory("heap-mapper-joern-test-")
    }

    def cleanup() {
        if (temporaryDirectory != null) {
            Files.walk(temporaryDirectory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }
    }

    def "runs Joern out of process and reads its versioned slice"() {
        given:
        def source = temporaryDirectory.resolve("artifact.c")
        Files.writeString(source, "int inspect_artifact(void *root) { return 0; }\n")
        def fixture = temporaryDirectory.resolve("slice.json")
        Files.writeString(fixture, minimalSlice(source))
        def invocation = temporaryDirectory.resolve("joern-arguments.txt")
        def joernParse = executable("joern-parse", '''#!/bin/sh
            set -eu
            output=""
            while [ "$#" -gt 0 ]; do
              if [ "$1" = "--output" ]; then
                shift
                output="$1"
              fi
              shift
            done
            printf 'fake cpg\n' > "$output"
        '''.stripIndent())
        def joern = executable("joern", """#!/bin/sh
            set -eu
            output=""
            printf '%s\\n' "\$@" > '${invocation}'
            for argument in "\$@"; do
              case "\$argument" in
                outputFile=*) output="\${argument#outputFile=}" ;;
              esac
            done
            cp '${fixture}' "\$output"
        """.stripIndent())
        def frontend = new JoernSourceFrontend(
            joernParse,
            joern,
            Duration.ofSeconds(5)
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(
            source,
            new TargetPoint("inspect_artifact", new SourceLocation(source.toString(), 10, 16))
        ))

        then:
        result instanceof SourceAnalysisResult.Success
        with(((SourceAnalysisResult.Success) result).slice()) {
            schemaVersion() == 1
            target().point().function() == "inspect_artifact"
            method().parameters()*.name() == ["root"]
            types()*.name() == ["Artifact"]
            nodes()*.kind()*.name() == ["CONTROL", "TARGET"]
        }

        and:
        def arguments = Files.readAllLines(invocation)
        arguments.contains("functionName=inspect_artifact")
        arguments.contains("targetLine=10")
        arguments.contains("targetColumn=16")
        arguments.any { it.startsWith("outputFile=") }
        arguments.any { it.endsWith("export-cpg-slice.sc") }
    }

    def "reports a failed Joern stage with its diagnostic output"() {
        given:
        def source = temporaryDirectory.resolve("broken.c")
        Files.writeString(source, "int broken(void) { return 0; }\n")
        def joernParse = executable("joern-parse", '''#!/bin/sh
            printf 'frontend exploded\n'
            exit 7
        '''.stripIndent())
        def joern = executable("joern", '''#!/bin/sh
            exit 99
        '''.stripIndent())
        def frontend = new JoernSourceFrontend(
            joernParse,
            joern,
            Duration.ofSeconds(5)
        )

        when:
        frontend.analyze(new SourceAnalysisRequest(
            source,
            new TargetPoint("broken", new SourceLocation(source.toString(), 1, 1))
        ))

        then:
        def error = thrown(IOException)
        error.message.contains("joern-parse failed with exit code 7")
        error.message.contains("frontend exploded")
    }

    def "runs target discovery out of process and reads its versioned catalog"() {
        given:
        def source = temporaryDirectory.resolve("artifact.c")
        Files.writeString(source, "int inspect_artifact(void *root) { return 0; }\n")
        def fixture = temporaryDirectory.resolve("operation-catalog.json")
        Files.writeString(fixture, minimalCatalog(source))
        def invocation = temporaryDirectory.resolve("discovery-arguments.txt")
        def joernParse = executable("joern-parse", '''#!/bin/sh
            set -eu
            output=""
            while [ "$#" -gt 0 ]; do
              if [ "$1" = "--output" ]; then
                shift
                output="$1"
              fi
              shift
            done
            printf 'fake cpg\n' > "$output"
        '''.stripIndent())
        def joern = executable("joern", """#!/bin/sh
            set -eu
            output=""
            printf '%s\\n' "\$@" > '${invocation}'
            for argument in "\$@"; do
              case "\$argument" in
                outputFile=*) output="\${argument#outputFile=}" ;;
              esac
            done
            cp '${fixture}' "\$output"
        """.stripIndent())
        def frontend = new JoernSourceFrontend(
            joernParse,
            joern,
            Duration.ofSeconds(5)
        )

        when:
        def catalog = frontend.discover(new OperationCatalogRequest(source))

        then:
        catalog.candidates().size() == 1
        def candidate = (OperationCandidate.FieldRead) catalog.candidates().first()
        candidate.target() == new TargetPoint(
            "inspect_artifact", new SourceLocation(source.toString(), 10, 16))
        candidate.baseSymbol() == "root"
        candidate.fieldName() == "payload"

        and:
        def arguments = Files.readAllLines(invocation)
        arguments.contains("sourceFile=${source.toAbsolutePath().normalize()}".toString())
        arguments.any { it.startsWith("outputFile=") }
        arguments.any { it.endsWith("discover-operation-candidates.sc") }
    }

    def "runs method operation flow export out of process"() {
        given:
        def source = temporaryDirectory.resolve("artifact.c")
        Files.writeString(source, "void inspect(void *root) {}\n")
        def fixture = temporaryDirectory.resolve("operation-flow.json")
        Files.writeString(fixture, minimalOperationFlow(source))
        def invocation = temporaryDirectory.resolve("flow-arguments.txt")
        def joernParse = executable("joern-parse", '''#!/bin/sh
            set -eu
            output=""
            while [ "$#" -gt 0 ]; do
              if [ "$1" = "--output" ]; then
                shift
                output="$1"
              fi
              shift
            done
            printf 'fake cpg\n' > "$output"
        '''.stripIndent())
        def joern = executable("joern", """#!/bin/sh
            set -eu
            output=""
            printf '%s\\n' "\$@" > '${invocation}'
            for argument in "\$@"; do
              case "\$argument" in
                outputFile=*) output="\${argument#outputFile=}" ;;
              esac
            done
            cp '${fixture}' "\$output"
        """.stripIndent())
        def frontend = new JoernSourceFrontend(joernParse, joern, Duration.ofSeconds(5))

        when:
        def graph = frontend.inspect(new OperationFlowRequest(source, "inspect"))

        then:
        graph.method().name() == "inspect"
        graph.operations()*.kind() == [heapmapper.cpg.OperationFlowGraph.Operation.Kind.FIELD_READ]

        and:
        def arguments = Files.readAllLines(invocation)
        arguments.contains("functionName=inspect")
        arguments.contains("sourceFile=${source.toAbsolutePath().normalize()}".toString())
        arguments.any { it.startsWith("outputFile=") }
        arguments.any { it.endsWith("export-operation-flow.sc") }
    }

    private SourceAnalysisResult analyzeWithRefusingJoern(String reasonJson) {
        def source = temporaryDirectory.resolve("artifact.c")
        Files.writeString(source, "int inspect_artifact(void *root) { return 0; }\n")
        def fixture = temporaryDirectory.resolve("slice.json")
        Files.writeString(fixture, minimalSlice(source))
        def joernParse = executable("joern-parse", '''#!/bin/sh
            output=""
            while [ "$#" -gt 0 ]; do
              if [ "$1" = "--output" ]; then
                shift
                output="$1"
              fi
              shift
            done
            printf 'fake cpg\n' > "$output"
        '''.stripIndent())
        def joern = executable("joern", """#!/bin/sh
            output=""
            reason=""
            for argument in "\$@"; do
              case "\$argument" in
                outputFile=*) output="\${argument#outputFile=}" ;;
                reasonFile=*) reason="\${argument#reasonFile=}" ;;
              esac
            done
            cp '${fixture}' "\$output"
            printf '%s' '${reasonJson}' > "\$reason"
            echo 'ambiguous target at artifact.c:10:16: 2 call expressions'
            exit 1
        """.stripIndent())
        def frontend = new JoernSourceFrontend(joernParse, joern, Duration.ofSeconds(5))
        frontend.analyze(new SourceAnalysisRequest(
            source,
            new TargetPoint("inspect_artifact", new SourceLocation(source.toString(), 10, 16))
        ))
    }

    def "a typed refusal of the slice exporter is reported as an unsupported target with the exporter's message"() {
        when:
        def result = analyzeWithRefusingJoern('{"reason":"AMBIGUOUS_TARGET","message":"ambiguous target at artifact.c:10:16: 2 call expressions"}')

        then:
        result instanceof SourceAnalysisResult.Unsupported
        def refused = (SourceAnalysisResult.Unsupported) result
        refused.reasonCode() == "AMBIGUOUS_TARGET"
        refused.reason() == "ambiguous target at artifact.c:10:16: 2 call expressions"
    }

    def "an export failure with #description stays a technical failure"() {
        when:
        analyzeWithRefusingJoern(reasonJson)

        then:
        def error = thrown(IOException)
        error.message.contains("joern export failed with exit code 1")
        error.message.contains("ambiguous target at artifact.c:10:16: 2 call expressions")

        where:
        description                       | reasonJson
        "an unknown reason code"          | '{"reason":"SOMETHING_ELSE","message":"ambiguous target at artifact.c:10:16: 2 call expressions"}'
        "a reason without a message"      | '{"reason":"AMBIGUOUS_TARGET","message":""}'
        "a malformed reason file"         | '{"reason":"AMBIGUOUS_TARGET",'
        "a reason that is not an object"  | '["AMBIGUOUS_TARGET"]'
    }

    def "the diagnostic of the refusal is the exporter's message, and a batch reports it as unsupported"() {
        given:
        def source = temporaryDirectory.resolve("artifact.c")
        Files.writeString(source, "int inspect_artifact(void *root) { return 0; }\n")
        def fixture = temporaryDirectory.resolve("slice.json")
        Files.writeString(fixture, minimalSlice(source))
        def joernParse = executable("joern-parse", '''#!/bin/sh
            output=""
            while [ "$#" -gt 0 ]; do
              if [ "$1" = "--output" ]; then
                shift
                output="$1"
              fi
              shift
            done
            printf 'fake cpg\n' > "$output"
        '''.stripIndent())
        def joern = executable("joern", """#!/bin/sh
            reason=""
            for argument in "\$@"; do
              case "\$argument" in reasonFile=*) reason="\${argument#reasonFile=}" ;; esac
            done
            echo 'creating project'
            printf '%s' '{"reason":"AMBIGUOUS_TARGET","message":"ambiguous target at artifact.c:10:16: 2 call expressions"}' > "\$reason"
            echo 'replpp error: exit code was 1'
            exit 1
        """.stripIndent())
        def frontend = new JoernSourceFrontend(joernParse, joern, Duration.ofSeconds(5))

        when:
        def session = frontend.openSession(source)
        def entries
        try (def open = session) {
            def target = new TargetPoint("inspect_artifact", new SourceLocation(source.toString(), 10, 16))
            entries = open.analyzeAll([target]).entries()
        }

        then:
        entries.size() == 1
        entries.first() instanceof JoernSliceBatchResult.Failure
        def failure = (JoernSliceBatchResult.Failure) entries.first()
        failure.kind() == JoernSliceBatchResult.FailureKind.UNSUPPORTED
        failure.reasonCode() == "AMBIGUOUS_TARGET"
        failure.diagnostic() == "ambiguous target at artifact.c:10:16: 2 call expressions"
    }

    def "a reason file left next to a successful export does not change the result"() {
        given:
        def source = temporaryDirectory.resolve("artifact.c")
        Files.writeString(source, "int inspect_artifact(void *root) { return 0; }\n")
        def fixture = temporaryDirectory.resolve("slice.json")
        Files.writeString(fixture, minimalSlice(source))
        def joernParse = executable("joern-parse", '''#!/bin/sh
            output=""
            while [ "$#" -gt 0 ]; do
              if [ "$1" = "--output" ]; then
                shift
                output="$1"
              fi
              shift
            done
            printf 'fake cpg\n' > "$output"
        '''.stripIndent())
        def joern = executable("joern", """#!/bin/sh
            output=""
            reason=""
            for argument in "\$@"; do
              case "\$argument" in
                outputFile=*) output="\${argument#outputFile=}" ;;
                reasonFile=*) reason="\${argument#reasonFile=}" ;;
              esac
            done
            cp '${fixture}' "\$output"
            printf '%s' '{"reason":"AMBIGUOUS_TARGET","message":"stale"}' > "\$reason"
        """.stripIndent())
        def frontend = new JoernSourceFrontend(joernParse, joern, Duration.ofSeconds(5))

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(
            source,
            new TargetPoint("inspect_artifact", new SourceLocation(source.toString(), 10, 16))
        ))

        then:
        result instanceof SourceAnalysisResult.Success
    }

    def "the refusal reader accepts only a known reason with a non-blank message"() {
        expect:
        JoernSourceSession.reasonFileFor(Path.of("w", "000003-slice.json")) == Path.of("w", "000003-slice-reason.json")
        JoernSourceSession.readRefusal(temporaryDirectory.resolve("absent.json")) == null

        when:
        def directory = Files.createDirectories(temporaryDirectory.resolve("reasons"))
        def write = { String name, String text -> Files.writeString(directory.resolve(name), text); directory.resolve(name) }

        then:
        JoernSourceSession.readRefusal(write("known.json", '{"reason":"AMBIGUOUS_TARGET","message":"ambiguous"}')).reasonCode() == "AMBIGUOUS_TARGET"
        JoernSourceSession.readRefusal(write("unknown.json", '{"reason":"TARGET_NOT_FOUND","message":"none"}')) == null
        JoernSourceSession.readRefusal(write("code.json", '{"reason":"ambiguous target","message":"x"}')) == null
        JoernSourceSession.readRefusal(write("blank.json", '{"reason":"AMBIGUOUS_TARGET","message":" "}')) == null
        JoernSourceSession.readRefusal(write("array.json", '[1]')) == null
        JoernSourceSession.readRefusal(write("missing.json", '{"message":"no reason"}')) == null
    }

    private Path executable(String name, String contents) {
        def path = temporaryDirectory.resolve(name)
        Files.writeString(path, contents)
        assert path.toFile().setExecutable(true)
        path
    }

    private static String minimalSlice(Path source) {
        """
        {
          "schema_version": 1,
          "target": {
            "function": "inspect_artifact",
            "location": {"file": "${source}", "line": 10, "column": 16},
            "node_id": "node:target"
          },
          "method": {
            "id": "method:inspect_artifact",
            "name": "inspect_artifact",
            "full_name": "inspect_artifact:int(Artifact*)",
            "return_type_id": "builtin:int",
            "location": {"file": "artifact.c", "line": 8, "column": 1},
            "parameters": [
              {
                "id": "parameter:root",
                "name": "root",
                "type_id": "type:Artifact",
                "pointer_depth": 1,
                "index": 0,
                "location": {"file": "artifact.c", "line": 8, "column": 22}
              }
            ]
          },
          "types": [
            {
              "id": "type:Artifact",
              "name": "Artifact",
              "kind": "STRUCT",
              "location": {"file": "artifact.c", "line": 3, "column": 1},
              "fields": [
                {
                  "name": "payload",
                  "kind": "INTEGER",
                  "type_id": "builtin:int",
                  "location": {"file": "artifact.c", "line": 4, "column": 9}
                },
                {
                  "name": "following",
                  "kind": "POINTER",
                  "type_id": "type:Artifact:pointer:1",
                  "referenced_type_id": "type:Artifact",
                  "location": {"file": "artifact.c", "line": 5, "column": 22}
                }
              ]
            }
          ],
          "nodes": [
            {
              "id": "node:condition",
              "kind": "CONTROL",
              "code": "root != NULL",
              "type_id": "builtin:bool",
              "location": {"file": "artifact.c", "line": 9, "column": 9},
              "definitions": [],
              "uses": [
                {
                  "id": "symbol:root",
                  "declaration_id": "parameter:root",
                  "name": "root",
                  "type_id": "type:Artifact",
                  "pointer_depth": 1
                }
              ],
              "field_accesses": [],
              "expression": {
                "kind": "BINARY",
                "operator": "NOT_EQUALS",
                "left": {"kind": "SYMBOL", "symbol_id": "symbol:root"},
                "right": {"kind": "NULL"}
              },
              "call": null
            },
            {
              "id": "node:target",
              "kind": "TARGET",
              "code": "root->payload",
              "type_id": "builtin:int",
              "location": {"file": "${source}", "line": 10, "column": 16},
              "definitions": [],
              "uses": [
                {
                  "id": "symbol:root",
                  "declaration_id": "parameter:root",
                  "name": "root",
                  "type_id": "type:Artifact",
                  "pointer_depth": 1
                }
              ],
              "field_accesses": [
                {
                  "base_symbol_id": "symbol:root",
                  "field_name": "payload",
                  "owner_type_id": "type:Artifact",
                  "result_type_id": "builtin:int",
                  "access": "READ"
                }
              ],
              "expression": {
                "kind": "FIELD",
                "base_symbol_id": "symbol:root",
                "field_name": "payload",
                "owner_type_id": "type:Artifact",
                "result_type_id": "builtin:int"
              },
              "call": null
            }
          ],
          "edges": [
            {
              "source_id": "node:condition",
              "target_id": "node:target",
              "kind": "CONTROL",
              "branch": "TRUE"
            }
          ]
        }
        """.stripIndent()
    }

    private static String minimalCatalog(Path source) {
        """
        {
          "schema_version": 1,
          "candidates": [
            {
              "kind": "FIELD_READ",
              "function": "inspect_artifact",
              "location": {
                "file": "${source.toAbsolutePath().normalize()}",
                "line": 10,
                "column": 16
              },
              "code": "root->payload",
              "base_symbol": "root",
              "field_name": "payload"
            }
          ]
        }
        """.stripIndent()
    }

    private static String minimalOperationFlow(Path source) {
        """
        {
          "schema_version": 1,
          "source_file": "${source.toAbsolutePath().normalize()}",
          "method": {
            "id": "method:inspect",
            "name": "inspect",
            "full_name": "inspect",
            "location": {"file": "${source}", "line": 1, "column": 1},
            "entry_id": "cfg:entry",
            "exit_id": "cfg:exit"
          },
          "symbols": [
            {
              "id": "symbol:root",
              "declaration_cpg_id": "node:root",
              "kind": "PARAMETER",
              "name": "root",
              "type_name": "Artifact*",
              "pointer_depth": 1,
              "location": {"file": "${source}", "line": 1, "column": 14}
            }
          ],
          "definitions": [
            {
              "id": "definition:root",
              "definition_cpg_id": "node:root",
              "symbol_id": "symbol:root",
              "origin": "PARAMETER_INPUT",
              "source_definition_ids": [],
              "producer_operation_id": null
            }
          ],
          "operations": [
            {
              "id": "operation:read",
              "cpg_node_id": "node:read",
              "kind": "FIELD_READ",
              "support": "SUPPORTED",
              "code": "root->value",
              "location": {"file": "${source}", "line": 1, "column": 20},
              "entry_reachable": true,
              "operand_symbol_id": "symbol:root",
              "reaching_definition_ids": ["definition:root"],
              "field_name": "value",
              "defined_symbol_id": null,
              "produced_definition_id": null,
              "reason": null
            }
          ],
          "cfg_edges": [
            {"source_id": "cfg:entry", "target_id": "operation:read", "branch": "NONE"},
            {"source_id": "operation:read", "target_id": "cfg:exit", "branch": "NONE"}
          ]
        }
        """.stripIndent()
    }
}
