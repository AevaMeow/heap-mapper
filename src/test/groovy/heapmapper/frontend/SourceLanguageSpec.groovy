package heapmapper.frontend

import spock.lang.Specification

import java.nio.file.Path

class SourceLanguageSpec extends Specification {

    def "detects #language from #file"() {
        expect:
        SourceLanguage.detect(Path.of(file)) == language

        where:
        file         | language
        "input.c"    | SourceLanguage.C
        "input.cc"   | SourceLanguage.CXX17
        "input.cpp"  | SourceLanguage.CXX17
        "input.cxx"  | SourceLanguage.CXX17
    }

    def "accepts a homogeneous C++17 source set"() {
        expect:
        SourceLanguage.detect([
            Path.of("first.cc"),
            Path.of("second.cpp"),
            Path.of("third.cxx")
        ]) == SourceLanguage.CXX17
    }

    def "rejects an unsupported source extension"() {
        when:
        SourceLanguage.detect(Path.of("input.hpp"))

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "unsupported source extension '.hpp' for input.hpp; " +
            "expected one of .c, .cc, .cpp, .cxx"
    }

    def "rejects a mixed C and C++17 source set"() {
        when:
        SourceLanguage.detect([Path.of("first.c"), Path.of("second.cpp")])

        then:
        def error = thrown(IllegalArgumentException)
        error.message == "mixed source languages are unsupported in one Joern session: " +
            "first.c is C, but second.cpp is CXX17"
    }
}
