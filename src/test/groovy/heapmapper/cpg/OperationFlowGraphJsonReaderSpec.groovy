package heapmapper.cpg

import com.fasterxml.jackson.databind.ObjectMapper
import spock.lang.Specification

class OperationFlowGraphJsonReaderSpec extends Specification {

    private static final ObjectMapper JSON = new ObjectMapper()

    def "reads a versioned operation flow graph without treating array order as CFG order"() {
        when:
        def graph = OperationFlowGraphJsonReader.readString(graphJson())

        then:
        graph.schemaVersion() == 1
        graph.method().name() == "inspect"
        graph.symbols()*.name() == ["p"]
        graph.operations()*.id() == ["operation:free", "operation:read"]
        graph.cfgEdges()*.sourceId() == ["cfg:entry", "operation:free", "operation:read"]
        graph.definitions().first().origin() == OperationFlowGraph.Definition.Origin.PARAMETER_INPUT
    }

    def "rejects an unknown graph schema version"() {
        given:
        def root = JSON.readTree(graphJson())
        root.put("schema_version", 2)

        when:
        OperationFlowGraphJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "unsupported operation flow graph schema_version: 2"
    }

    def "rejects a reaching definition for a different symbol"() {
        given:
        def root = JSON.readTree(graphJson())
        root.withArray("symbols").addObject()
            .put("id", "symbol:q")
            .put("declaration_cpg_id", "node:q")
            .put("kind", "PARAMETER")
            .put("name", "q")
            .put("type_name", "Cell*")
            .put("pointer_depth", 1)
            .set("location", root.get("method").get("location").deepCopy())
        root.withArray("definitions")[0].put("symbol_id", "symbol:q")

        when:
        OperationFlowGraphJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "reaching definition symbol does not match operation operand: operation:free"
    }

    def "rejects an entry reachability flag that disagrees with CFG"() {
        given:
        def root = JSON.readTree(graphJson())
        root.withArray("operations")[0].put("entry_reachable", false)

        when:
        OperationFlowGraphJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "operation entry_reachable disagrees with CFG: operation:read"
    }

    private static String graphJson() {
        '''
        {
          "schema_version": 1,
          "source_file": "fixture.c",
          "method": {
            "id": "method:inspect",
            "name": "inspect",
            "full_name": "inspect",
            "location": {"file": "fixture.c", "line": 1, "column": 1},
            "entry_id": "cfg:entry",
            "exit_id": "cfg:exit"
          },
          "symbols": [
            {
              "id": "symbol:p",
              "declaration_cpg_id": "node:p",
              "kind": "PARAMETER",
              "name": "p",
              "type_name": "Cell*",
              "pointer_depth": 1,
              "location": {"file": "fixture.c", "line": 1, "column": 14}
            }
          ],
          "definitions": [
            {
              "id": "definition:p",
              "definition_cpg_id": "node:p",
              "symbol_id": "symbol:p",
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
              "code": "p->value",
              "location": {"file": "fixture.c", "line": 11, "column": 5},
              "entry_reachable": true,
              "operand_symbol_id": "symbol:p",
              "reaching_definition_ids": ["definition:p"],
              "field_name": "value",
              "defined_symbol_id": null,
              "produced_definition_id": null,
              "reason": null
            },
            {
              "id": "operation:free",
              "cpg_node_id": "node:free",
              "kind": "FREE",
              "support": "SUPPORTED",
              "code": "free(p)",
              "location": {"file": "fixture.c", "line": 10, "column": 5},
              "entry_reachable": true,
              "operand_symbol_id": "symbol:p",
              "reaching_definition_ids": ["definition:p"],
              "field_name": null,
              "defined_symbol_id": null,
              "produced_definition_id": null,
              "reason": null
            }
          ],
          "cfg_edges": [
            {"source_id": "operation:free", "target_id": "operation:read", "branch": "NONE"},
            {"source_id": "cfg:entry", "target_id": "operation:free", "branch": "NONE"},
            {"source_id": "operation:read", "target_id": "cfg:exit", "branch": "NONE"}
          ]
        }
        '''.stripIndent()
    }
}
