package heapmapper.cpg

import com.fasterxml.jackson.databind.ObjectMapper
import spock.lang.Specification

class OperationCandidateCatalogJsonReaderSpec extends Specification {

    private static final ObjectMapper JSON = new ObjectMapper()

    def "reads and deterministically orders supported operation candidates"() {
        when:
        def catalog = OperationCandidateCatalogJsonReader.readString(catalogJson())

        then:
        catalog.schemaVersion() == 1
        catalog.candidates()*.kind() == [
            OperationCandidate.Kind.FIELD_READ,
            OperationCandidate.Kind.FREE
        ]
        catalog.candidates()*.target()*.location()*.line() == [14, 22]

        and:
        def read = (OperationCandidate.FieldRead) catalog.candidates()[0]
        read.target().function() == "inspect"
        read.target().location() == new SourceLocation("uaf_cell.c", 14, 20)
        read.code() == "head->next"
        read.baseSymbol() == "head"
        read.fieldName() == "next"

        and:
        def free = (OperationCandidate.Free) catalog.candidates()[1]
        free.code() == "free(second)"
        free.argumentSymbol() == "second"

        when:
        catalog.candidates().add(free)

        then:
        thrown(UnsupportedOperationException)
    }

    def "rejects an unknown operation catalog schema version"() {
        given:
        def root = JSON.readTree(catalogJson())
        root.put("schema_version", 2)

        when:
        OperationCandidateCatalogJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "unsupported operation catalog schema_version: 2"
    }

    def "rejects an unsupported operation candidate kind"() {
        given:
        def root = JSON.readTree(catalogJson())
        root.withArray("candidates")[0].put("kind", "RETURN")

        when:
        OperationCandidateCatalogJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "unsupported operation candidate kind 'RETURN'"
    }

    def "requires variant-specific operation metadata"() {
        given:
        def root = JSON.readTree(catalogJson())
        root.withArray("candidates")[1].remove("field_name")

        when:
        OperationCandidateCatalogJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "operation catalog is missing non-blank string 'field_name'"
    }

    def "requires an exact candidate source column"() {
        given:
        def root = JSON.readTree(catalogJson())
        root.withArray("candidates")[0].get("location").putNull("column")

        when:
        OperationCandidateCatalogJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "operation candidate location requires integer 'column'"
    }

    def "rejects duplicate target points"() {
        given:
        def root = JSON.readTree(catalogJson())
        def candidates = root.withArray("candidates")
        candidates[1].put("function", "inspect")
        candidates[1].set("location", candidates[0].get("location").deepCopy())

        when:
        OperationCandidateCatalogJsonReader.parse(root)

        then:
        def error = thrown(IllegalArgumentException)
        error.message.startsWith("duplicate operation candidate target: TargetPoint[")
    }

    private static String catalogJson() {
        '''
        {
          "schema_version": 1,
          "candidates": [
            {
              "kind": "FREE",
              "function": "inspect",
              "location": {"file": "uaf_cell.c", "line": 22, "column": 5},
              "code": "free(second)",
              "argument_symbol": "second"
            },
            {
              "kind": "FIELD_READ",
              "function": "inspect",
              "location": {"file": "uaf_cell.c", "line": 14, "column": 20},
              "code": "head->next",
              "base_symbol": "head",
              "field_name": "next"
            }
          ]
        }
        '''.stripIndent()
    }
}
