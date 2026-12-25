package heapmapper.frontend

import heapmapper.cpg.CpgSlice
import heapmapper.cpg.CpgNode
import heapmapper.cpg.DeclarationFacts
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.CpgPathExtractor
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.extractor.CpgToPathTranslator
import heapmapper.extractor.EntryPointerSymbolResolver
import heapmapper.extractor.ExtractedCpgPath
import heapmapper.extractor.ExtractedPath
import heapmapper.extractor.UnsupportedCpgTranslationException
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Stepwise

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

import static heapmapper.cpg.DeclarationFacts.Status.UNAVAILABLE
import static heapmapper.extractor.ExtractedCpgPath.Declaration.Storage.UNKNOWN

@Stepwise
@Requires({ System.getProperty("heapmapper.joern.cli") != null })
class ClangDeclarationFallbackSpec extends Specification {

    private static final String FIXTURES = "src/test/resources/frontend/pointer-initialization/"

    @Shared
    JoernSourceFrontend frontend

    @Shared
    Map<Path, JoernSourceSession> sessions = [:]

    def setupSpec() {
        def joern = Path.of(System.getProperty("heapmapper.joern.cli"))
        frontend = new JoernSourceFrontend(joern.resolve("joern-parse"), joern.resolve("joern"),
                Duration.ofMinutes(5), new ClangCxx17EligibilityValidator(),
                new ClangDeclarations("/nonexistent/clang", Duration.ofSeconds(30), 64L << 20))
    }

    def cleanupSpec() {
        sessions.values().each { it.close() }
    }

    private JoernSourceSession session(Path source) {
        sessions.computeIfAbsent(source) { frontend.openSession(it) }
    }

    def "without Clang the declaration facts of a source are unavailable"() {
        when:
        def facts = session(Path.of(FIXTURES + "decl_static.c").toAbsolutePath())
                .declarationFacts(Path.of(FIXTURES + "decl_static.c").toAbsolutePath())

        then:
        facts.status() == UNAVAILABLE
        !facts.technicalFailure()
        facts.declarations().isEmpty()
    }

    def "without Clang a static local pointer assigned before its first read keeps the Joern-only declaration"() {
        given:
        def run = prepare(FIXTURES + "decl_static.c", "inspect_static_local", 18, 11)

        expect:
        run.failure == null
        storageOf(run, "cached") == UNKNOWN
        run.translated.document().operations().findAll { it instanceof PathOperation.Declare } ==
            [new PathOperation.Declare("cached", new PointerValue.UninitializedPtr())]
        run.generation.status() == TestDataGenerationResult.Status.SUCCESS
    }

    def "without Clang a #storage local pointer read before any assignment keeps the conservative refusal"() {
        given:
        def run = prepare(file, function, 14, 15)

        expect:
        storageOf(run, name) == UNKNOWN
        run.translated == null
        run.failure.reason() == UnsupportedCpgTranslationException.Reason.UNDETERMINED_DECLARATION_STATE
        run.failure.getMessage().contains("the slice does not show whether it has static storage")

        where:
        storage     | file                                 | function                 | name
        "static"    | FIXTURES + "decl_static_null.c"      | "inspect_static_null"    | "preset"
        "automatic" | FIXTURES + "decl_auto_null_read.c"   | "inspect_auto_null_read" | "current"
    }

    private Map prepare(String file, String function, int line, int column) {
        def source = Path.of(file).toAbsolutePath()
        def session = session(source)
        def target = new TargetPoint(function, new SourceLocation(source.toString(), line, column))
        def result = session.analyze(source, target)
        assert result instanceof SourceAnalysisResult.Success: result
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def path = new CpgPathExtractor().extract(slice, target, session.declarationFacts(source))
        def run = [slice: slice, path: path, translated: null, failure: null, generation: null]
        try {
            run.translated = new CpgToPathTranslator().translate(path,
                    new CpgStructureExtractor().extract(slice),
                    new EntryPointerSymbolResolver().resolve(slice, path).symbolId())
            run.generation = new GeneratedTestDataGenerator().generate((ExtractedPath) run.translated)
        } catch (UnsupportedCpgTranslationException error) {
            run.failure = error
        }
        run
    }

    private static ExtractedCpgPath.Declaration.Storage storageOf(Map run, String name) {
        def local = run.slice.nodes().find {
            it.kind() == CpgNode.Kind.LOCAL && it.definitions()*.name().contains(name)
        }
        run.path.declarations()[local.definitions().first().id()].storage()
    }
}
