package heapmapper.cpg

import heapmapper.cpg.DeclarationFacts.Declaration
import heapmapper.cpg.DeclarationFacts.Kind
import heapmapper.cpg.DeclarationFacts.Status
import heapmapper.cpg.DeclarationFacts.Storage
import spock.lang.Specification

import java.time.Duration

class DeclarationFactsSpec extends Specification {

    def "a local is found by #description"() {
        given:
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, [
                local("inspect", "second", 10, 11, 10),
                local("other", "second", 40, 11, 40),
                local("inspect", "current", 20, 11, 20)
        ])

        expect:
        def match = facts.match(function, name, line, column)
        match.found() && !match.ambiguous() && match.declaration().line() == expected

        where:
        description                           | function  | name     | line | column | expected
        "its function, name and line"         | "inspect" | "second" | 10   | null    | 10
        "the same name in another function"   | "other"   | "second" | 40   | null    | 40
        "the start line of a multi-line form" | "inspect" | "second" | 10   | 5       | 10
    }

    def "a multi-line declaration is found by its start line as well as by the line of its name"() {
        given:
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, [
                local("inspect", "second", 23, 9, 22)
        ])

        expect:
        facts.match("inspect", "second", 22, 10).declaration().startLine() == 22
        facts.match("inspect", "second", 23, 9).declaration().line() == 23
        facts.match("inspect", "second", 24, 9) == DeclarationFacts.Match.NONE
    }

    def "another function, another name or another line is not matched"() {
        given:
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, [
                local("inspect", "second", 10, 11, 10)
        ])

        expect:
        facts.match("other", "second", 10, 11) == DeclarationFacts.Match.NONE
        facts.match("inspect", "third", 10, 11) == DeclarationFacts.Match.NONE
        facts.match("inspect", "second", 11, 11) == DeclarationFacts.Match.NONE
    }

    def "two locals with one name on one line are ambiguous unless the column separates them"() {
        given:
        def inner = local("inspect", "current", 10, 30, 10)
        def outer = local("inspect", "current", 10, 11, 10)
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, [outer, inner])

        expect:
        def ambiguous = facts.match("inspect", "current", 10, null)
        !ambiguous.found() && ambiguous.ambiguous()
        facts.match("inspect", "current", 10, 30).declaration().is(inner)
        facts.match("inspect", "current", 10, 11).declaration().is(outer)
        facts.match("inspect", "current", 10, 20).ambiguous()
    }

    def "a column outside the line of the name does not decide an ambiguity"() {
        given:
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, [
                local("inspect", "current", 11, 9, 10),
                local("inspect", "current", 11, 30, 10)
        ])

        expect:
        facts.match("inspect", "current", 10, 9).ambiguous()
    }

    def "a declaration without coordinates is never matched"() {
        given:
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, [
                new Declaration("inspect", Kind.LOCAL, "current", "Cell *", Storage.AUTOMATIC,
                        false, null, null, null, null)
        ])

        expect:
        facts.match("inspect", "current", 10, 11) == DeclarationFacts.Match.NONE
        facts.match("inspect", "current", null, null) == DeclarationFacts.Match.NONE
    }

    def "parameters are not locals and facts that are #situation never match"() {
        given:
        def parameter = new Declaration("inspect", Kind.PARAMETER, "head", "Cell *",
                Storage.AUTOMATIC, false, 5, 20, 5, 20)
        def facts = new DeclarationFacts(Status.AVAILABLE, "test", "", Duration.ZERO, [parameter])

        expect:
        facts.match("inspect", "head", 5, 20) == DeclarationFacts.Match.NONE

        and:
        def unusable = new DeclarationFacts(status, "test", "diagnostic", Duration.ZERO,
                [local("inspect", "second", 10, 11, 10)])
        !unusable.available()
        !unusable.match("inspect", "second", 10, 11).found()

        where:
        situation                | status
        "were not requested"     | Status.UNAVAILABLE
        "could not be compiled"  | Status.COMPILE_ERROR
        "timed out"              | Status.TIMEOUT
    }

    def "only statuses between unavailable and available are technical failures"() {
        expect:
        DeclarationFacts.Status.values().findAll { it != Status.AVAILABLE && it != Status.UNAVAILABLE } ==
            DeclarationFacts.Status.values().findAll {
                new DeclarationFacts(it, "test", "", Duration.ZERO, []).technicalFailure()
            }
        DeclarationFacts.NONE.status() == Status.UNAVAILABLE
        DeclarationFacts.NONE.declarations().isEmpty()
    }

    private static Declaration local(String function, String name, int line, int column, int startLine) {
        new Declaration(function, Kind.LOCAL, name, "Cell *", Storage.AUTOMATIC, true,
                line, column, startLine, 5)
    }

    def "a declaration keeps whether its address is taken and a declaration without this knowledge stays conservative"() {
        expect:
        def explicit = new Declaration("inspect", Kind.LOCAL, "current", "Cell *", Storage.AUTOMATIC,
                false, false, 10, 3, 10, 1)
        explicit.addressTaken() == false
        def unknown = new Declaration("inspect", Kind.LOCAL, "current", "Cell *", Storage.AUTOMATIC,
                false, 10, 3, 10, 1)
        unknown.addressTaken()
        new Declaration("inspect", Kind.LOCAL, "current", "Cell *", Storage.AUTOMATIC,
                false, true, 10, 3, 10, 1).addressTaken()
    }
}
