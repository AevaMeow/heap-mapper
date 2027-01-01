package heapmapper.frontend

import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.model.LifetimeEndReason
import heapmapper.model.LifetimeState
import heapmapper.model.MemoryOrigin
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path


@Requires({ System.getProperty("heapmapper.joern.cli") != null &&
    Files.isExecutable(Path.of("/usr/bin/clang")) })
class ObjectLifetimeSourceSpec extends Specification {

    private static final String FIXTURES = "src/test/resources/frontend/object-lifetime/"
    private static final def AT_1 = new PointerValue.KnownPtr(1)
    private static final def AT_2 = new PointerValue.KnownPtr(2)

    @Shared
    JoernSourceFrontend frontend

    @Shared
    Map<Path, JoernSourceSession> sessions = [:]

    def setupSpec() {
        frontend = new JoernSourceFrontend(Path.of(System.getProperty("heapmapper.joern.cli")))
    }

    def cleanupSpec() {
        sessions.values().each { it.close() }
    }

    def "#fixture@#line:#column: the lifetime of the input object ends by #endReason and the model reports #kind"() {
        given:
        def run = prepare(fixture, function, line, column)

        expect:
        run.status == SourceTargetBatchResult.Status.GENERATED
        run.mapping.status() == ResultStatus.VIOLATION
        run.mapping.violationKind() == ViolationKind.valueOf(kind)
        run.mapping.terminalOperationIndex() == run.translated.document().operations().size() - 1
        run.mapping.object(1).origin() == MemoryOrigin.HEAP
        run.mapping.object(1).lifetime() == LifetimeState.EXPIRED
        run.mapping.object(1).endReason() == LifetimeEndReason.valueOf(endReason)
        run.mapping.inputStructure().get(1).lifetime() == LifetimeState.LIVE
        run.data.objects()*.id() == ["object_1"]
        run.data.metadata().replayViolationKind() == ViolationKind.valueOf(kind)

        where:
        fixture                 | function                | line | column | kind             | endReason
        "double_free_head.c"    | "release_twice"         | 14   | 5      | "DOUBLE_FREE"    | "DEALLOCATED"
        "double_free_alias.c"   | "release_alias_twice"   | 15   | 5      | "DOUBLE_FREE"    | "DEALLOCATED"
        "alias_after_free.c"    | "release_through_alias" | 15   | 11     | "USE_AFTER_FREE" | "DEALLOCATED"
        "use_after_free_root.c" | "release_then_read"     | 14   | 11     | "USE_AFTER_FREE" | "DEALLOCATED"
    }

    def "the first free of a double free is a correct deallocation of a live object"() {
        given:
        def run = prepare("double_free_head.c", "release_twice", 13, 5)

        expect:
        run.status == SourceTargetBatchResult.Status.GENERATED
        run.mapping.status() == ResultStatus.SAFE
        run.mapping.object(1).lifetime() == LifetimeState.EXPIRED
        run.mapping.object(1).endReason() == LifetimeEndReason.DEALLOCATED
    }

    def "a free of a second name of the same object sees the ended lifetime, not a second object"() {
        given:
        def run = prepare("double_free_alias.c", "release_alias_twice", 15, 5)

        expect:
        run.translated.document().operations() == [
                new PathOperation.Constraint("head != NULL"),
                new PathOperation.Declare("alias", new PointerValue.UnknownPtr()),
                new PathOperation.Assign("alias", "head"),
                new PathOperation.Free("head"),
                new PathOperation.Free("alias")]
        run.mapping.variables() == [head: AT_1, alias: AT_1]
        run.mapping.diagnostic() == "double free of pointer alias"
    }

    def "a dereference after the scope of a local object ended is a use after scope exit"() {
        given:
        def run = prepare("use_after_scope.c", "after_scope", 21, 11)

        expect:
        run.status == SourceTargetBatchResult.Status.GENERATED
        run.translated.document().operations() == [
                new PathOperation.Constraint("head != NULL"),
                new PathOperation.Declare("dangling", new PointerValue.NullPtr()),
                new PathOperation.Assign("dangling", "NULL"),
                new PathOperation.EnterScope(),
                new PathOperation.AddrOf("local", MemoryOrigin.AUTOMATIC),
                new PathOperation.Assign("local.next", "head"),
                new PathOperation.Assign("dangling", "local"),
                new PathOperation.LeaveScope(),
                new PathOperation.Deref("dangling.next")]
        run.mapping.status() == ResultStatus.VIOLATION
        run.mapping.violationKind() == ViolationKind.USE_AFTER_SCOPE_EXIT
        run.mapping.diagnostic() == "dereference after the scope of the object ended for pointer dangling"
        run.mapping.object(2).origin() == MemoryOrigin.AUTOMATIC
        run.mapping.object(2).lifetime() == LifetimeState.EXPIRED
        run.mapping.object(2).endReason() == LifetimeEndReason.SCOPE_EXIT
        !run.mapping.object(2).input()
        run.mapping.object(2).pointerFields() == [next: AT_1]
        run.mapping.inputStructure().keySet() == [1] as Set
        run.mapping.variables() == [head: AT_1, dangling: AT_2]
        run.data.objects()*.id() == ["object_1"]
    }

    def "a free of NULL ends no lifetime and the path stays SAFE"() {
        given:
        def run = prepare("free_null.c", "release_null", 14, 5)

        expect:
        run.status == SourceTargetBatchResult.Status.GENERATED
        run.mapping.status() == ResultStatus.SAFE
        run.mapping.variables() == [head: AT_1, second: new PointerValue.NullPtr()]
        run.mapping.objects().size() == 1
        run.mapping.object(1).lifetime() == LifetimeState.LIVE
    }

    def "a free of an object that is not heap memory is a refusal that names the origin, not a violation"() {
        given:
        def run = prepare("free_local.c", "free_local", 15, 5)

        expect:
        run.status == SourceTargetBatchResult.Status.UNSUPPORTED
        run.reason == "BACKEND_UNSUPPORTED"
        run.mapping == null
        def diagnostic = run.generated.diagnostic()
        diagnostic == "free does not apply to the AUTOMATIC object 2 referenced by current"
    }

    def "a free guarded by a NULL comparison of a pointer read from a field is refused before the mapper runs"() {
        given:
        def run = prepare("free_null_guarded.c", "release_guarded_null", 16, 9)

        expect:
        run.status == SourceTargetBatchResult.Status.UNSUPPORTED
        run.reason == "BACKEND_ALIAS_REFINEMENT_UNSUPPORTED"
        run.mapping == null
        run.generated.diagnostic() == "backend cannot refine independently materialized pointers by equality"
    }

    private Map prepare(String fixture, String function, int line, int column) {
        def source = Path.of(FIXTURES, fixture).toAbsolutePath()
        def session = sessions.computeIfAbsent(source) { frontend.openSession(source) }
        def point = new TargetPoint(function, new SourceLocation(source.toString(), line, column))
        def entry = new SourceTargetBatchOrchestrator(session::declarationFacts)
                .process(session.analyzeAll([point])).entries().getFirst()
        def artifacts = entry.artifacts()
        def failure = entry.status() == SourceTargetBatchResult.Status.GENERATED
                ? null : entry
        [source: source, status: entry.status(), reason: entry.reasonCode(),
         translated: artifacts?.translatedPath(), mapping: artifacts?.mappingResult(),
         data: artifacts?.generatedTestData(), generated: failure]
    }
}
