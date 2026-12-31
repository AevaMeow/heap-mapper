package heapmapper.frontend

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import heapmapper.cpg.DeclarationFacts.Declaration
import heapmapper.cpg.DeclarationFacts.Kind
import heapmapper.cpg.DeclarationFacts.Status
import heapmapper.cpg.DeclarationFacts.Storage
import spock.lang.Requires
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration

class ClangDeclarationsSpec extends Specification {

    private static final ObjectMapper JSON = new ObjectMapper()
    private static final String CLANG = "/usr/bin/clang"
    private static final Duration LIMIT = Duration.ofSeconds(30)
    private static final Path CONTROL = Path.of(
            "src/test/resources/frontend/pointer-initialization/decl_kinds.c").toAbsolutePath()

    @TempDir
    Path temp

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "reads #kind of a control file as #storage with initializer #initialized"() {
        given:
        def facts = reader().read(CONTROL)

        expect:
        facts.status() == Status.AVAILABLE
        facts.diagnostic().isEmpty()
        def declaration = facts.declarations().find {
            it.function() == function && it.name() == name && it.line() == line
        }
        declaration != null
        declaration.kind() == Kind.LOCAL
        declaration.storage() == Storage.valueOf(storage)
        declaration.initialized() == initialized
        declaration.type() == type
        declaration.startLine() == startLine

        where:
        kind                                        | function        | name               | line| storage    | initialized| type     | startLine
        "an automatic pointer without initializer"  | "inspect_decls" | "automatic"        | 21  | "AUTOMATIC" | false      | "Cell *" | 21
        "an automatic pointer with NULL"            | "inspect_decls" | "from_param"       | 22  | "AUTOMATIC" | true       | "Cell *" | 22
        "an automatic pointer with zero"            | "inspect_decls" | "from_field"       | 23  | "AUTOMATIC" | true       | "Cell *" | 23
        "a pointer declared through a typedef"      | "inspect_decls" | "via_typedef"      | 24  | "AUTOMATIC" | true       | "CellPtr" | 24
        "a register pointer"                        | "inspect_decls" | "in_register"      | 25  | "AUTOMATIC" | false      | "Cell *" | 25
        "an extern declaration inside a function"   | "inspect_decls" | "file_scope_pointer" | 26  | "EXTERN"   | false      | "Cell *" | 26
        "a static pointer without initializer"      | "inspect_decls" | "cached"           | 18  | "STATIC"   | false      | "Cell *" | 18
        "a static pointer with explicit NULL"       | "inspect_decls" | "preset"           | 19  | "STATIC"   | true       | "Cell *" | 19
        "a static pointer with zero"                | "inspect_decls" | "zeroed"           | 20  | "STATIC"   | true       | "Cell *" | 20
        "the first of several declarators"          | "inspect_decls" | "first"            | 31  | "AUTOMATIC" | true       | "Cell *" | 31
        "the last of several declarators"           | "inspect_decls" | "third"            | 31  | "AUTOMATIC" | false      | "Cell *" | 31
        "a pointer of an outer block"               | "inspect_decls" | "nested"           | 33  | "AUTOMATIC" | true       | "Cell *" | 33
        "a pointer of a nested block with the same name"| "inspect_decls" | "nested"           | 36  | "AUTOMATIC" | true       | "Cell *" | 36
        "a pointer of another function"             | "other_function"| "automatic"        | 58  | "AUTOMATIC" | false      | "Cell *" | 58
    }

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "the address-of operator marks #description as having its address taken, while #untouched does not"() {
        given:
        def source = Files.writeString(temp.resolve("addresses.c"), """#include <stddef.h>
typedef struct Cell { int value; struct Cell *next; } Cell;
static void set(Cell **slot, Cell *value) { *slot = value; }
void inspect(Cell *head) {
    Cell *passed;
    set(&passed, head);
    Cell *bracketed;
    set(&(bracketed), head);
    Cell *indexed = head;
    Cell *sized;
    Cell *plain;
    plain = head;
    (void)indexed[0];
    (void)sizeof(sized);
}
""")
        def facts = reader().read(source)

        expect:
        facts.status() == Status.AVAILABLE
        facts.declarations().findAll { it.function() == "inspect" && it.kind() == Kind.LOCAL }
                .collectEntries { [(it.name()): it.addressTaken()] } == [
                passed: true, bracketed: true, indexed: false, sized: false, plain: false]

        where:
        description                        | untouched
        "a pointer passed with & to a call" | "a pointer used as an array or in sizeof"
    }

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "an address is taken by #description, and an ordinary use of the value is not an address"() {
        given:
        def source = Files.writeString(temp.resolve("address_forms.c"), """#include <stddef.h>
typedef struct Cell { int value; struct Cell *next; } Cell;
void inspect(Cell *head, int flag) {
    Cell *plain;
    Cell *paren;
    Cell *casted;
    Cell *builtin;
    Cell *indexed;
    Cell *copied;
    Cell *sized;
    Cell *used;
    Cell **a = &plain;
    Cell **b = &(paren);
    Cell **c = (Cell **)(void *)&casted;
    Cell **d = __builtin_addressof(builtin);
    Cell **e = &indexed[0];
    Cell **slots[2] = {a, b, c, d, e};
    copied = plain ? head : head;
    (void)sizeof(sized);
    used = head;
    (void)slots[flag];
    (void)copied;
    (void)used;
    (void)indexed[0];
}
""")
        def facts = reader().read(source)

        expect:
        facts.status() == Status.AVAILABLE
        facts.declarations().findAll { it.function() == "inspect" && it.kind() == Kind.LOCAL && it.name() in taken }
                .every { it.addressTaken() }
        facts.declarations().findAll { it.function() == "inspect" && it.kind() == Kind.LOCAL && !(it.name() in taken) }
                .every { !it.addressTaken() }

        where:
        description                                             | taken
        "&variable, &(variable), a cast of &variable, __builtin_addressof and &array[0]" | ["plain", "paren", "casted", "builtin", "indexed"]
    }

    def "an address-of operand without a declaration id makes every variable of that name count as addressed"() {
        given:
        def reference = [kind: "DeclRefExpr", name: "current", inner: []]
        def addressOf = [kind: "UnaryOperator", opcode: "&", isPostfix: false, inner: [reference]]
        def root = unit([inspect([variable([id: "decl:1"]), variable([id: "decl:2", name: "other"])],
                [kind: "UnaryOperator", opcode: "&", inner: [[kind: "ParenExpr", inner: [addressOf]]]])])

        when:
        def facts = ClangDeclarations.addressFacts(root)
        def locals = ClangDeclarations.locals(root, CONTROL, Files.readAllBytes(CONTROL))

        then:
        !facts.ids()
        facts.names() == ["current"] as Set
        locals*.addressTaken() == [true, false]
    }

    def "a declaration the AST does not identify by id is addressed, and __builtin_addressof through a cast is read"() {
        given:
        def reference = [kind: "DeclRefExpr", name: "current", referencedDecl: [id: "decl:1", kind: "VarDecl"], inner: []]
        def call = [kind: "CallExpr", inner: [
                [kind: "ImplicitCastExpr", inner: [[kind: "DeclRefExpr", name: "__builtin_addressof",
                                                  referencedDecl: [id: "fn:1", kind: "FunctionDecl"], inner: []]]],
                [kind: "ImplicitCastExpr", inner: [reference]]]]
        def root = unit([inspect([variable([id: "decl:1"]), variable([:])], [kind: "ExprStmt", inner: [call]])])

        expect:
        ClangDeclarations.addressFacts(root).ids() == ["decl:1"] as Set
        ClangDeclarations.locals(root, CONTROL, Files.readAllBytes(CONTROL))*.addressTaken() == [true, true]
        ClangDeclarations.AddressFacts.UNKNOWN.taken(JSON.valueToTree([kind: "VarDecl", id: "decl:1"]))
    }

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "the control file declares that no automatic pointer without initializer has its address taken"() {
        given:
        def facts = reader().read(CONTROL)

        expect:
        def uninitialized = facts.declarations().findAll {
            it.kind() == Kind.LOCAL && it.storage() == Storage.AUTOMATIC && !it.initialized()
        }
        uninitialized*.name() == ["automatic", "in_register", "third", "automatic"]
        uninitialized*.addressTaken() == [false, false, false, false]
    }

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "lines that the AST omits are restored and a multi-line declaration keeps both of its lines"() {
        given:
        def facts = reader().read(CONTROL)
        def lines = Files.readAllLines(CONTROL)

        expect:
        def typeFirst = facts.declarations().find { it.name() == "type_first" }
        typeFirst.line() == 30
        typeFirst.column() == 10
        typeFirst.startLine() == 29
        lines[29].indexOf("type_first") + 1 == typeFirst.column()
        lines[28].strip() == "Cell"

        and:
        def automatic = facts.declarations().find {
            it.function() == "inspect_decls" && it.name() == "automatic"
        }
        lines[automatic.line() - 1].indexOf("automatic") + 1 == automatic.column()
        lines[automatic.startLine() - 1].indexOf("Cell") + 1 == automatic.startColumn()
        facts.elapsed() > Duration.ZERO

        and:
        facts.declarations().groupBy { it.function() }.keySet() ==
            ["helper", "inspect_decls", "other_function"] as Set
        facts.declarations().findAll { it.kind() == Kind.PARAMETER }*.name() ==
            ["p", "head", "count", "head"]
        facts.declarations().findAll { it.kind() == Kind.PARAMETER }.every {
            it.storage() == Storage.AUTOMATIC && !it.initialized()
        }
    }

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "file-scope variables and static functions do not produce static locals"() {
        given:
        def facts = reader().read(CONTROL)

        expect:
        facts.declarations().findAll { it.kind() == Kind.LOCAL }*.function().toSet() ==
            ["inspect_decls", "other_function"] as Set
        facts.declarations().findAll { it.name() == "file_scope_pointer" }*.storage() == [Storage.EXTERN]
        !facts.declarations().any { it.function() == "helper" && it.kind() == Kind.LOCAL }
    }

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "columns are counted in Unicode code points and confirmed against the source bytes"() {
        given:
        def control = Path.of("src/test/resources/frontend/pointer-initialization/decl_match.c")
                .toAbsolutePath()
        def lines = Files.readAllLines(control)

        when:
        def facts = reader().read(control)

        then:
        facts.status() == Status.AVAILABLE
        def current = facts.declarations().find {
            it.function() == "inspect_utf8_columns" && it.name() == "current"
        }
        current.line() == 58
        current.column() == 21
        lines.get(57).substring(20).startsWith("current")

        and:
        def locals = facts.declarations().findAll { it.kind() == Kind.LOCAL }
        locals.size() == 13
        locals.every { it.column() != null }
        locals.every { lines.get(it.line() - 1).substring(it.column() - 1).startsWith(it.name()) }
        locals.every { lines.get(it.startLine() - 1).substring(it.startColumn() - 1).startsWith("Cell") ||
                lines.get(it.startLine() - 1).substring(it.startColumn() - 1).startsWith("static") }
    }

    def "a compiler that is not installed is unavailable, and nothing is started"() {
        when:
        def facts = new ClangDeclarations("/nonexistent/clang", LIMIT, 1 << 20).read(CONTROL)

        then:
        facts.status() == Status.UNAVAILABLE
        !facts.technicalFailure()
        facts.declarations().isEmpty()
        facts.diagnostic().contains("/nonexistent/clang")
    }

    def "a compiler file that cannot be executed is a launch error"() {
        given:
        def broken = temp.resolve("not-executable")
        Files.writeString(broken, "#!/bin/sh\nexit 0\n")

        when:
        def facts = new ClangDeclarations(broken.toString(), LIMIT, 1 << 20).read(CONTROL)

        then:
        facts.status() == Status.LAUNCH_ERROR
        facts.technicalFailure()
        facts.diagnostic().toLowerCase().contains("permission")
    }

    @Requires({ Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "a control file that Clang cannot compile is a compile error that keeps the compiler diagnostic"() {
        given:
        def source = temp.resolve("broken.c")
        Files.writeString(source, "struct Cell { int value; };\nvoid inspect(struct Cell *head) {\n" +
                "    struct Cell *p = ;\n}\n")

        when:
        def facts = reader().read(source)

        then:
        facts.status() == Status.COMPILE_ERROR
        facts.technicalFailure()
        facts.diagnostic().contains("error:")
        facts.declarations().isEmpty()
    }

    def "a compiler that #behaviour is reported as #status"() {
        given:
        def fake = temp.resolve("fake-clang")
        Files.writeString(fake, "#!/bin/sh\n" + script + "\n")
        Files.setPosixFilePermissions(fake, PosixFilePermissions.fromString("rwxr-xr-x"))

        when:
        def facts = new ClangDeclarations(fake.toString(), Duration.ofSeconds(5), 1 << 20).read(CONTROL)

        then:
        facts.status() == Status.valueOf(status)
        facts.technicalFailure()
        facts.diagnostic()

        where:
        behaviour                             | script                      | status
        "prints something that is not JSON"   | "echo 'not an AST'"         | "INVALID_AST"
        "prints JSON that is not an AST root" | $/echo '{"kind": "Other"}'/$        | "UNSUPPORTED_AST"
        "prints more than one JSON document"  | "echo '{}'; echo '{}'"      | "INVALID_AST"
    }

    def "a compiler that does not finish in time is a timeout"() {
        given:
        def slow = temp.resolve("slow-clang")
        Files.writeString(slow, "#!/bin/sh\nsleep 20\n")
        Files.setPosixFilePermissions(slow, PosixFilePermissions.fromString("rwxr-xr-x"))

        when:
        def facts = new ClangDeclarations(slow.toString(), Duration.ofMillis(500), 1 << 20).read(CONTROL)

        then:
        facts.status() == Status.TIMEOUT
        facts.diagnostic().contains("timed out")
    }

    def "a local declaration #condition is classified as #storage"() {
        given:
        def root = unit([function([], variable)])

        expect:
        def locals = ClangDeclarations.locals(root, CONTROL, Files.readAllBytes(CONTROL))
        locals.size() == 1
        locals.first().storage() == Storage.valueOf(storage)
        locals.first().line() == line

        where:
        condition                               | variable                                | storage       | line
        "without storageClass inside a function" | variable([:])                           | "AUTOMATIC"   | 3
        "with an unknown storageClass"           | variable([storageClass: "__weird"])     | "UNSUPPORTED" | 3
        "with an explicit auto"                  | variable([storageClass: "auto"])        | "AUTOMATIC"   | 3
        "with static inside a function"          | variable([storageClass: "static"])      | "STATIC"      | 3
        "with thread-local storage"              | variable([storageClass: "static", tls: "static"]) | "UNSUPPORTED" | 3
        "without a position of its name"         | [kind: "VarDecl", name: "current", inner: []] | "AUTOMATIC" | null
    }

    def "a static declaration outside any function is not a local and a parameter is not a local"() {
        given:
        def global = variable([storageClass: "static"], 1)
        def parameter = [kind: "ParmVarDecl", name: "head", inner: []]
        def root = unit([global, function([parameter], variable([init: "c"]))])

        when:
        def declarations = ClangDeclarations.locals(root, CONTROL, Files.readAllBytes(CONTROL))

        then:
        declarations*.name() == ["head", "current"]
        declarations*.kind() == [Kind.PARAMETER, Kind.LOCAL]
        declarations*.storage() == [Storage.AUTOMATIC, Storage.AUTOMATIC]
        declarations.find { it.name() == "current" }.initialized()
    }

    private static ClangDeclarations reader() {
        new ClangDeclarations(CLANG, LIMIT, 64L << 20)
    }

    private static Map variable(Map properties = [:], int line = 3) {
        [kind: "VarDecl", name: "current", type: [qualType: "Cell *"],
         loc: [offset: 60, file: CONTROL.toString(), line: line, col: 9], inner: []] + properties
    }

    private static Map inspect(List variables, Map... statements) {
        [kind: "FunctionDecl", name: "inspect",
         inner: [[kind: "CompoundStmt", inner: [[kind: "DeclStmt", inner: variables]] + statements.toList()]]]
    }

    private static Map function(List parameters, Map... variables) {
        [kind: "FunctionDecl", name: "inspect",
         inner: parameters + [[kind: "CompoundStmt", inner: [[kind: "DeclStmt", inner: variables.toList()]]]]]
    }

    private static JsonNode unit(List topLevels) {
        JSON.valueToTree([kind: "TranslationUnitDecl", inner: topLevels])
    }
}
