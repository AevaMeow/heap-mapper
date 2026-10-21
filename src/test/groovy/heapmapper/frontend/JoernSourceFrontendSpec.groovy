package heapmapper.frontend

import heapmapper.cpg.SourceLocation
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
        Files.writeString(fixture, minimalSlice())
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

    private Path executable(String name, String contents) {
        def path = temporaryDirectory.resolve(name)
        Files.writeString(path, contents)
        assert path.toFile().setExecutable(true)
        path
    }

    private static String minimalSlice() {
        '''
        {
          "schema_version": 1,
          "target": {
            "function": "inspect_artifact",
            "location": {"file": "artifact.c", "line": 10, "column": 16},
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
              "location": {"file": "artifact.c", "line": 10, "column": 16},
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
        '''.stripIndent()
    }
}
