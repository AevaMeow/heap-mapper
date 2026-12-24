package heapmapper.frontend

import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

@Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
class ClangCxx17EligibilityValidatorSpec extends Specification {

    @Shared
    Cxx17EligibilityValidator.TranslationUnit translationUnit

    def setupSpec() {
        def source = Path.of(
            "src/test/resources/frontend/cpp_eligibility_cases.cpp").toAbsolutePath()
        translationUnit = new ClangCxx17EligibilityValidator(
            "/usr/bin/clang", Duration.ofSeconds(20), 8 * 1024 * 1024)
            .validate(source)
    }

    def "accepts a complete trivial recursive aggregate with implicit special members"() {
        expect:
        translationUnit.target("eligible") instanceof Cxx17EligibilityValidator.Eligible
    }

    def "rejects #function as #reason"() {
        when:
        def result = translationUnit.target(function)

        then:
        result instanceof Cxx17EligibilityValidator.Unsupported
        ((Cxx17EligibilityValidator.Unsupported) result).reason() == reason
        ((Cxx17EligibilityValidator.Unsupported) result).diagnostic()

        where:
        function                 | reason
        "class_target"           | Cxx17EligibilityValidator.Reason.CLASS_UNSUPPORTED
        "constructor_target"     | Cxx17EligibilityValidator.Reason.USER_CONSTRUCTOR_UNSUPPORTED
        "destructor_target"      | Cxx17EligibilityValidator.Reason.USER_DESTRUCTOR_UNSUPPORTED
        "default_target"         | Cxx17EligibilityValidator.Reason.DEFAULT_MEMBER_INITIALIZER_UNSUPPORTED
        "inheritance_target"     | Cxx17EligibilityValidator.Reason.INHERITANCE_UNSUPPORTED
        "virtual_target"         | Cxx17EligibilityValidator.Reason.VIRTUAL_METHOD_UNSUPPORTED
        "private_target"         | Cxx17EligibilityValidator.Reason.NON_PUBLIC_FIELD_UNSUPPORTED
        "method_record_target"   | Cxx17EligibilityValidator.Reason.RECORD_METHOD_UNSUPPORTED
        "conversion_target"      | Cxx17EligibilityValidator.Reason.RECORD_METHOD_UNSUPPORTED
        "template_method_target" | Cxx17EligibilityValidator.Reason.RECORD_METHOD_UNSUPPORTED
        "reference_field_target" | Cxx17EligibilityValidator.Reason.REFERENCE_UNSUPPORTED
        "smart_target"           | Cxx17EligibilityValidator.Reason.SMART_POINTER_UNSUPPORTED
        "static_target"          | Cxx17EligibilityValidator.Reason.STATIC_FIELD_UNSUPPORTED
        "wrong_field_target"     | Cxx17EligibilityValidator.Reason.FIELD_TYPE_UNSUPPORTED
        "no_self_target"         | Cxx17EligibilityValidator.Reason.SELF_POINTER_FIELD_REQUIRED
        "bit_field_target"       | Cxx17EligibilityValidator.Reason.BIT_FIELD_UNSUPPORTED
        "wrong_return"           | Cxx17EligibilityValidator.Reason.TARGET_SIGNATURE_UNSUPPORTED
        "wrong_parameters"       | Cxx17EligibilityValidator.Reason.TARGET_SIGNATURE_UNSUPPORTED
        "reference_parameter"    | Cxx17EligibilityValidator.Reason.REFERENCE_UNSUPPORTED
        "variadic_target"        | Cxx17EligibilityValidator.Reason.TARGET_SIGNATURE_UNSUPPORTED
        "overloaded"             | Cxx17EligibilityValidator.Reason.AMBIGUOUS_TARGET_FUNCTION
        "namespaced"             | Cxx17EligibilityValidator.Reason.NAMESPACE_TARGET_UNSUPPORTED
        "templated"              | Cxx17EligibilityValidator.Reason.FUNCTION_TEMPLATE_UNSUPPORTED
        "member"                 | Cxx17EligibilityValidator.Reason.MEMBER_FUNCTION_UNSUPPORTED
        "uses_new"               | Cxx17EligibilityValidator.Reason.CXX_NEW_UNSUPPORTED
        "uses_delete"            | Cxx17EligibilityValidator.Reason.CXX_DELETE_UNSUPPORTED
        "uses_free"              | Cxx17EligibilityValidator.Reason.C_FREE_UNSUPPORTED
        "constructs_object"      | Cxx17EligibilityValidator.Reason.CXX_OBJECT_CONSTRUCTION_UNSUPPORTED
        "local_reference"        | Cxx17EligibilityValidator.Reason.REFERENCE_UNSUPPORTED
        "static_local_target"    | Cxx17EligibilityValidator.Reason.STATIC_LOCAL_UNSUPPORTED
    }

    def "accepts automatic local pointers and names the rejected static local"() {
        expect:
        translationUnit.target("automatic_local_target") instanceof Cxx17EligibilityValidator.Eligible

        when:
        def result = translationUnit.target("static_local_target")

        then:
        ((Cxx17EligibilityValidator.Unsupported) result).diagnostic().contains("static local 'saved'")
    }

    def "reports invalid C++ syntax as unsupported rather than a technical failure"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-invalid-cxx-")
        def source = directory.resolve("invalid.cpp")
        Files.writeString(source, "struct Broken {\n")
        def validator = new ClangCxx17EligibilityValidator(
            "/usr/bin/clang", Duration.ofSeconds(20), 8 * 1024 * 1024)

        when:
        def result = validator.validate(source).target("target")

        then:
        result instanceof Cxx17EligibilityValidator.Unsupported
        ((Cxx17EligibilityValidator.Unsupported) result).reason() ==
            Cxx17EligibilityValidator.Reason.INVALID_CXX17_SOURCE

        cleanup:
        if (directory != null) {
            Files.walk(directory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }
    }

    def "reports an abnormal Clang exit as a technical failure"() {
        given:
        def directory = Files.createTempDirectory("heap-mapper-crashed-clang-")
        def source = directory.resolve("input.cpp")
        def compiler = directory.resolve("clang-crash")
        Files.writeString(source, "struct Cell { int value; Cell *next; };\n")
        Files.writeString(compiler, '''#!/bin/sh
            printf 'simulated compiler crash\n' >&2
            exit 70
        '''.stripIndent())
        assert compiler.toFile().setExecutable(true)
        def validator = new ClangCxx17EligibilityValidator(
            compiler.toString(), Duration.ofSeconds(5), 8 * 1024 * 1024)

        when:
        validator.validate(source)

        then:
        def error = thrown(IOException)
        error.message.contains("failed with exit code 70")
        error.message.contains("simulated compiler crash")

        cleanup:
        if (directory != null) {
            Files.walk(directory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }
    }
}
