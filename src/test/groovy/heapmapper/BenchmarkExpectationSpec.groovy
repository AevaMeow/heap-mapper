package heapmapper

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import heapmapper.mapper.AddressMapper
import heapmapper.model.InfeasiblePathException
import heapmapper.model.ResultStatus
import heapmapper.parser.PathParser
import spock.lang.Specification

import java.nio.file.Path
import java.util.Locale

class BenchmarkExpectationSpec extends Specification {

    private static final ObjectMapper JSON = new ObjectMapper()
    private static final List<String> MANIFESTS = [
        "benchmarks/internal-v1/manifest.json",
        "benchmarks/composite-v1/manifest.json"]

    def "normalized case #id keeps the declared mapper outcome #expected"() {
        given:
        def document = PathParser.loadDocument(Path.of(file))

        when:
        def result = new AddressMapper(
                document.entryPointer(), document.targetFunction(), document.structure())
                .processPath(document.operations())

        then:
        result.status() == ResultStatus.valueOf(expected.toUpperCase(Locale.ROOT))
        diagnostic == null || result.diagnostic().contains(diagnostic)

        where:
        row << rows().findAll { it[1] != "unsat" }
        id = row[0]
        expected = row[1]
        diagnostic = row[2]
        file = row[3]
    }

    def "normalized case #id stays infeasible: #diagnostic"() {
        given:
        def document = PathParser.loadDocument(Path.of(file))

        when:
        new AddressMapper(
                document.entryPointer(), document.targetFunction(), document.structure())
                .processPath(document.operations())

        then:
        def error = thrown(InfeasiblePathException)
        error.message.contains(diagnostic)

        where:
        row << rows().findAll { it[1] == "unsat" }
        id = row[0]
        diagnostic = row[2]
        file = row[3]
    }

    def "exactly the thirteen genuinely contradictory cases remain infeasible"() {
        expect:
        rows().count { it[1] == "unsat" } == 13

        and:
        rows().find { it[0] == "I05-equality-conflict" } == [
            "I05-equality-conflict", "safe", null,
            "benchmarks/internal-v1/cases/I05-equality-conflict.json"]
    }

    def "the formerly misclassified constraints now yield one shared input object"() {
        when:
        def result = new AddressMapper().processPath([
                new heapmapper.model.PathOperation.Constraint("p != NULL"),
                new heapmapper.model.PathOperation.Constraint("q != NULL"),
                new heapmapper.model.PathOperation.Constraint("p == q")])

        then:
        result.status() == ResultStatus.SAFE
        result.env() == [p: 1, q: 1]
        result.inputAddresses() == [1] as Set
        result.objects().size() == 1
    }

    private static List<List<Object>> rows() {
        MANIFESTS.collectMany { manifest ->
            JsonNode root = JSON.readTree(Path.of(manifest).toFile())
            Path directory = Path.of(manifest).parent
            var rows = new ArrayList<List<Object>>()
            for (JsonNode item : root.get("cases")) {
                String expected = item.get("expected").asText()
                JsonNode diagnostic = item.get("expected_diagnostic")
                rows.add([
                    item.get("id").asText(),
                    expected,
                    diagnostic == null ? null : diagnostic.asText(),
                    directory.resolve(item.get("input").asText()).toString()
                ])
            }
            rows
        }
    }
}
