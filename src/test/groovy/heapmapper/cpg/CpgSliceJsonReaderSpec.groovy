package heapmapper.cpg

import com.fasterxml.jackson.databind.ObjectMapper
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.OperationProvenance
import heapmapper.model.FieldModel
import heapmapper.model.PathDocument
import heapmapper.model.PathOperation
import heapmapper.model.StructureModel
import spock.lang.Specification

class CpgSliceJsonReaderSpec extends Specification {

    private static final ObjectMapper JSON = new ObjectMapper()

    def "reads a minimal versioned CPG slice"() {
        when:
        def slice = CpgSliceJsonReader.readString(minimalSlice())

        then:
        slice.schemaVersion() == 1
        slice.target().point().function() == "inspect"
        slice.target().point().location() == new SourceLocation("cell.c", 12, 18)
        slice.target().nodeId() == "node:target"
        slice.method().parameters()*.name() == ["head"]
        slice.nodes()*.id() == ["node:condition", "node:target"]
        slice.nodes()[0].expression() instanceof CpgExpression.Binary
        slice.nodes()[0].expression().operator() == CpgExpression.BinaryOperator.EQUALS
        slice.edges()[0].kind() == CpgEdge.Kind.CONTROL
        slice.edges()[0].branch() == CpgEdge.BranchPolarity.FALSE
    }

    def "rejects an unknown CPG slice schema version"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.put("schema_version", 2)

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "unsupported CPG slice schema_version: 2"
    }

    def "rejects a CPG slice without a target"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.remove("target")

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "CPG slice is missing object 'target'"
    }

    def "rejects duplicate CPG node ids"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("nodes").add(root.withArray("nodes")[0].deepCopy())

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "duplicate CPG node id: node:condition"
    }

    def "rejects an edge that references a missing node"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("edges").add(JSON.readTree('''
            {
              "source_id": "node:missing",
              "target_id": "node:target",
              "kind": "DATA",
              "branch": "NONE",
              "symbol_id": "symbol:head"
            }
        '''))

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "edge references missing source node: node:missing"
    }

    def "rejects a target bound to a non-target node"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.get("target").put("node_id", "node:condition")
        root.get("target").get("location").put("line", 7)
        root.get("target").get("location").put("column", 9)

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "target node must have kind TARGET: node:condition"
    }

    def "rejects conflicting identities for the same symbol"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("nodes")[1].withArray("uses")[0]
            .put("declaration_id", "node:condition")

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "conflicting CPG symbol identity: symbol:head"
    }

    def "requires structured semantics for control nodes"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("nodes")[0].remove("expression")

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "CONTROL node requires a structured expression"
    }

    def "requires symbol metadata to match its parameter declaration"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("nodes").each { node ->
            node.withArray("uses").each { symbol -> symbol.put("pointer_depth", 0) }
        }

        when:
        CpgSliceJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "symbol does not match parameter declaration: symbol:head"
    }

    def "preserves recursive Cell type identity"() {
        when:
        def slice = CpgSliceJsonReader.readString(minimalSlice())
        def cell = slice.types()[0]

        then:
        cell.id() == "type:Cell"
        cell.name() == "Cell"
        cell.kind() == CpgTypeDecl.Kind.STRUCT
        cell.fields()*.name() == ["value", "next"]
        cell.fields()[0].kind() == CpgTypeDecl.FieldKind.INTEGER
        cell.fields()[0].pointerDepth() == 0
        cell.fields()[1].kind() == CpgTypeDecl.FieldKind.POINTER
        cell.fields()[1].pointerDepth() == 1
        cell.fields()[1].referencedTypeId() == "type:Cell"
    }

    def "reads explicit pointer depth from a version 1 field"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("types")[0].withArray("fields")[1].put("pointer_depth", 2)

        when:
        def slice = CpgSliceJsonReader.parse(root)

        then:
        slice.types()[0].fields()[1].pointerDepth() == 2
    }

    def "accepts arbitrary type and field names"() {
        given:
        def json = minimalSlice()
            .replace("Cell", "Artifact")
            .replace("value", "payload")
            .replace("next", "following")

        when:
        def type = CpgSliceJsonReader.readString(json).types()[0]

        then:
        type.id() == "type:Artifact"
        type.name() == "Artifact"
        type.fields()*.name() == ["payload", "following"]
        type.fields()[1].referencedTypeId() == "type:Artifact"
    }

    def "reads the optional position of a symbol occurrence without making it part of the symbol identity"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("nodes")[0].withArray("uses")[0]
            .put("location", JSON.readTree('{"file": "cell.c", "line": 7, "column": 15}'))

        when:
        def slice = CpgSliceJsonReader.parse(root)
        def plain = CpgSliceJsonReader.readString(minimalSlice())

        then:
        def located = slice.nodes()[0].uses()[0]
        located.location() == new SourceLocation("cell.c", 7, 15)
        located == plain.nodes()[0].uses()[0]
        located.hashCode() == plain.nodes()[0].uses()[0].hashCode()
        plain.nodes()[0].uses()[0].location() == null
        located.toString().contains("line=7")
    }

    def "a symbol position without a column is read as a position with no column"() {
        given:
        def root = JSON.readTree(minimalSlice())
        root.withArray("nodes")[0].withArray("uses")[0]
            .put("location", JSON.readTree('{"file": "cell.c", "line": 7}'))

        when:
        def slice = CpgSliceJsonReader.parse(root)

        then:
        def located = slice.nodes()[0].uses()[0].location()
        located == new SourceLocation("cell.c", 7, null)
        located.line() == 7
        located.column() == null
    }

    def "requires provenance to align with normalized operations"() {
        given:
        def document = new PathDocument(
            new StructureModel("Cell", [
                FieldModel.intField("value"),
                FieldModel.pointerField("next", "Cell")
            ]),
            "head",
            "inspect",
            [new PathOperation.Constraint("head != NULL")]
        )

        when:
        new ExtractedPath(document, [])

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "operation provenance count must match path operation count"

        when:
        def extracted = new ExtractedPath(document, [
            new OperationProvenance(
                0,
                OperationPhase.INITIAL_STATE_CONSTRAINT,
                new SourceLocation("cell.c", 5, 9),
                "inspect",
                ["node:condition"],
                "head == NULL",
                "the false CFG branch reaches the target"
            )
        ])

        then:
        extracted.document() == document
        extracted.provenance()[0].phase() == OperationPhase.INITIAL_STATE_CONSTRAINT
    }

    def "does not allow a runtime side effect to be labeled as initial state"() {
        given:
        def document = new PathDocument(
            new StructureModel("Cell", [
                FieldModel.intField("value"),
                FieldModel.pointerField("next", "Cell")
            ]),
            "head",
            "inspect",
            [new PathOperation.Free("head")]
        )
        def provenance = new OperationProvenance(
            0,
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            new SourceLocation("cell.c", 11, 5),
            "inspect",
            ["node:free"],
            "free(head)",
            "free changes object lifetime inside the target"
        )

        when:
        new ExtractedPath(document, [provenance])

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "initial-state operation must be a constraint at index 0"
    }

    private static String minimalSlice() {
        return '''
            {
              "schema_version": 1,
              "target": {
                "function": "inspect",
                "location": {"file": "cell.c", "line": 12, "column": 18},
                "node_id": "node:target"
              },
              "method": {
                "id": "method:inspect",
                "name": "inspect",
                "full_name": "inspect:void(Cell*)",
                "return_type_id": "builtin:void",
                "location": {"file": "cell.c", "line": 6, "column": 1},
                "parameters": [
                  {
                    "id": "parameter:head",
                    "name": "head",
                    "type_id": "type:Cell",
                    "pointer_depth": 1,
                    "index": 0,
                    "location": {"file": "cell.c", "line": 6, "column": 19}
                  }
                ]
              },
              "types": [
                {
                  "id": "type:Cell",
                  "name": "Cell",
                  "kind": "STRUCT",
                  "location": {"file": "cell.c", "line": 1, "column": 1},
                  "fields": [
                    {
                      "name": "value",
                      "kind": "INTEGER",
                      "type_id": "builtin:int",
                      "location": {"file": "cell.c", "line": 2, "column": 5}
                    },
                    {
                      "name": "next",
                      "kind": "POINTER",
                      "type_id": "type:Cell:pointer",
                      "referenced_type_id": "type:Cell",
                      "location": {"file": "cell.c", "line": 3, "column": 5}
                    }
                  ]
                }
              ],
              "nodes": [
                {
                  "id": "node:condition",
                  "kind": "CONTROL",
                  "code": "head == NULL",
                  "type_id": "builtin:bool",
                  "location": {"file": "cell.c", "line": 7, "column": 9},
                  "definitions": [],
                  "uses": [
                    {
                      "id": "symbol:head",
                      "declaration_id": "parameter:head",
                      "name": "head",
                      "type_id": "type:Cell",
                      "pointer_depth": 1
                    }
                  ],
                  "field_accesses": [],
                  "expression": {
                    "kind": "BINARY",
                    "operator": "EQUALS",
                    "left": {"kind": "SYMBOL", "symbol_id": "symbol:head"},
                    "right": {"kind": "NULL"}
                  },
                  "call": null
                },
                {
                  "id": "node:target",
                  "kind": "TARGET",
                  "code": "head->value",
                  "type_id": "builtin:int",
                  "location": {"file": "cell.c", "line": 12, "column": 18},
                  "definitions": [],
                  "uses": [
                    {
                      "id": "symbol:head",
                      "declaration_id": "parameter:head",
                      "name": "head",
                      "type_id": "type:Cell",
                      "pointer_depth": 1
                    }
                  ],
                  "field_accesses": [
                    {
                      "base_symbol_id": "symbol:head",
                      "field_name": "value",
                      "owner_type_id": "type:Cell",
                      "result_type_id": "builtin:int",
                      "access": "READ"
                    }
                  ],
                  "expression": {
                    "kind": "FIELD",
                    "base_symbol_id": "symbol:head",
                    "field_name": "value",
                    "owner_type_id": "type:Cell",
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
                  "branch": "FALSE"
                }
              ]
            }
        '''
    }
}
