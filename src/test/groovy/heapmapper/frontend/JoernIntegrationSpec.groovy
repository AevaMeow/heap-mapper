package heapmapper.frontend

import heapmapper.cpg.CpgEdge
import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgNode
import heapmapper.cpg.OperationCandidate
import heapmapper.cpg.OperationFlowGraph
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.extractor.CpgPathElement
import heapmapper.extractor.CpgPathExtractor
import heapmapper.extractor.CpgStructureExtractor
import heapmapper.extractor.CpgToPathTranslator
import heapmapper.extractor.DynamicObjectSequenceAnalyzer
import heapmapper.extractor.DynamicObjectSequenceResult
import heapmapper.extractor.EntryPointerSymbolResolver
import heapmapper.extractor.OperationPhase
import heapmapper.extractor.UnsupportedCpgTranslationException
import heapmapper.execution.ExecutableTestResult
import heapmapper.generator.GeneratedTestData
import heapmapper.generator.GeneratedTestDataGenerator
import heapmapper.generator.TestDataGenerationResult
import heapmapper.model.FieldModel
import heapmapper.model.PathOperation
import heapmapper.model.PointerValue
import heapmapper.model.ResultStatus
import heapmapper.model.ViolationKind
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import heapmapper.pipeline.SourceTargetExecutionOrchestrator
import heapmapper.pipeline.SourceTargetExecutionResult
import spock.lang.Requires
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

class JoernIntegrationSpec extends Specification {

    private static final EntryPointerSymbolResolver ENTRY_POINTERS =
        new EntryPointerSymbolResolver()

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "reuses one real CPG for discovery flow and multiple target slices"() {
        given:
        def source = Path.of("examples/source/uaf_cell.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )
        def workspace

        when:
        def catalog
        def graph
        def firstSlice
        def secondSlice
        def repeatedSlice
        def metrics
        try (def session = frontend.openSession(source)) {
            workspace = session.workspace()
            catalog = session.discover()
            graph = session.inspect("inspect")
            def targets = catalog.candidates()*.target()
            firstSlice = session.analyze(targets.find { it.location().line() == 22 })
            secondSlice = session.analyze(targets.find { it.location().line() == 24 })
            repeatedSlice = session.analyze(targets.find { it.location().line() == 24 })
            metrics = session.metrics()
        }

        then:
        catalog.candidates()*.target()*.location()*.line() == [14, 19, 22, 24]
        graph.method().name() == "inspect"
        ((SourceAnalysisResult.Success) firstSlice).slice().target().point().location().line() == 22
        ((SourceAnalysisResult.Success) secondSlice).slice().target().point().location().line() == 24
        repeatedSlice == secondSlice
        metrics.exports()*.kind() == [
            JoernSessionMetrics.ExportKind.DISCOVERY,
            JoernSessionMetrics.ExportKind.OPERATION_FLOW,
            JoernSessionMetrics.ExportKind.TARGET_SLICE,
            JoernSessionMetrics.ExportKind.TARGET_SLICE,
            JoernSessionMetrics.ExportKind.TARGET_SLICE
        ]
        metrics.exports()*.outcome().unique() == [JoernSessionMetrics.Outcome.SUCCESS]
        !Files.exists(workspace)
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null &&
        Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "generates and executes multiple targets independently from one real CPG"() {
        given:
        def source = Path.of("examples/source/uaf_cell.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def generated
        try (def session = frontend.openSession(source)) {
            def targets = session.discover().candidates()
                .findAll { it.target().location().line() in [22, 24] }
                *.target()
            generated = new SourceTargetBatchOrchestrator().process(
                session.analyzeAll(targets))
        }
        def executed = new SourceTargetExecutionOrchestrator().process(generated)

        then:
        generated.entries()*.target()*.location()*.line() == [22, 24]
        generated.entries()*.status() == [
            SourceTargetBatchResult.Status.GENERATED,
            SourceTargetBatchResult.Status.GENERATED
        ]
        generated.entries()*.artifacts()*.mappingResult()*.status() == [
            ResultStatus.SAFE,
            ResultStatus.VIOLATION
        ]
        generated.entries()[1].artifacts().mappingResult().violationKind() ==
            ViolationKind.USE_AFTER_FREE
        generated.entries()*.generatedStructureSize()*.objectCount() == [2, 2]

        and: "execution observations remain target-specific"
        executed.entries()*.target() == generated.entries()*.target()
        executed.entries()*.status().unique() == [
            SourceTargetExecutionResult.Status.EXECUTED]
        executed.entries()*.compilationStatus().unique() == [
            SourceTargetExecutionResult.CompilationStatus.SUCCEEDED]
        executed.entries()*.runStatus().unique() == [
            SourceTargetExecutionResult.RunStatus.COMPLETED]
        executed.entries()*.targetReachStatus().unique() == [
            SourceTargetExecutionResult.TargetReachStatus.REACHED]
        executed.entries()*.pathVerificationStatus().unique() == [
            SourceTargetExecutionResult.PathVerificationStatus.PATH_NOT_VERIFIED]
        executed.entries()*.execution()*.status() == [
            ExecutableTestResult.Status.UNRELATED_ASAN_ERROR,
            ExecutableTestResult.Status.TARGET_ASAN_ERROR
        ]
        executed.entries()*.sanitizerStatus().unique() == [
            SourceTargetExecutionResult.SanitizerStatus.REPORTED]
        executed.entries()*.diagnosticCorrelation() == [
            SourceTargetExecutionResult.DiagnosticCorrelation.NOT_MATCHED_TARGET,
            SourceTargetExecutionResult.DiagnosticCorrelation.MATCHED_TARGET
        ]
        executed.entries()[1].execution().sanitizerViolationKind() ==
            ViolationKind.USE_AFTER_FREE
        executed.entries()[1].execution().expectedDiagnosticMatched()
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "builds one real CPG for an explicit source set and maps slices to original files"() {
        given:
        def artifact = Path.of("examples/source/artifact.c").toAbsolutePath()
        def packet = Path.of(
            "src/test/resources/frontend/session_packet.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def catalog
        def artifactSlice
        def packetSlice
        def packetFlow
        def metrics
        try (def session = frontend.openSession([packet, artifact])) {
            packetFlow = session.inspect(packet, "inspect_packet")
            catalog = session.discover()
            def artifactTarget = catalog.candidates().find {
                it.target().function() == "inspect_artifact"
            }.target()
            def packetTarget = catalog.candidates().find {
                it.target().function() == "inspect_packet"
            }.target()
            artifactSlice = session.analyze(artifact, artifactTarget)
            packetSlice = session.analyze(packet, packetTarget)
            metrics = session.metrics()
        }

        then:
        packetFlow.method().name() == "inspect_packet"
        catalog.candidates()*.target()*.function().toSet() ==
            ["inspect_artifact", "inspect_packet"] as Set
        ((SourceAnalysisResult.Success) artifactSlice).slice().target().point().location().file() ==
            artifact.toString()
        ((SourceAnalysisResult.Success) packetSlice).slice().target().point().location().file() ==
            packet.toString()
        metrics.exports()*.kind().count(JoernSessionMetrics.ExportKind.DISCOVERY) == 2
        metrics.exports()*.kind().count(JoernSessionMetrics.ExportKind.TARGET_SLICE) == 2
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "exports method-wide operation flow and confirms a UAF sequence"() {
        given:
        def source = Path.of("examples/source/uaf_cell.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def graph = frontend.inspect(new OperationFlowRequest(source, "inspect"))
        def results = new DynamicObjectSequenceAnalyzer().analyze(graph)

        then:
        graph.method().name() == "inspect"
        graph.operations()*.location()*.line().containsAll([14, 19, 22, 24])
        graph.operations().find { it.location().line() == 22 }.reachingDefinitionIds().size() == 1
        graph.operations().find { it.location().line() == 24 }.reachingDefinitionIds().size() == 1

        and:
        def uaf = results.find {
            it.sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE &&
                it.target().location().line() == 24
        }
        uaf != null
        uaf.status() == DynamicObjectSequenceResult.Status.CONFIRMED
        uaf.finalTarget() == new TargetPoint(
            "inspect", new SourceLocation(source.toString(), 24, 18))

        when: "the final operation is selected through the unchanged one-target request"
        def selected = frontend.analyze(new SourceAnalysisRequest(source, uaf.finalTarget()))

        then:
        selected instanceof SourceAnalysisResult.Success
        ((SourceAnalysisResult.Success) selected).slice().target().point() == uaf.finalTarget()
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "preserves aliases reassignments branches unreachable code and unsupported expressions"() {
        given:
        def source = Path.of(
            "src/test/resources/frontend/operation_sequences.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def graph = frontend.inspect(new OperationFlowRequest(source, "inspect_sequences"))
        def results = new DynamicObjectSequenceAnalyzer().analyze(graph)

        then: "the direct alias identifies the same value for UAF and double-free"
        results.any {
            it.sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE &&
                it.target().location().line() == 13 &&
                it.status() == DynamicObjectSequenceResult.Status.CONFIRMED
        }
        results.any {
            it.sequence() == DynamicObjectSequenceResult.Sequence.DOUBLE_FREE &&
                it.target().location().line() == 14 &&
                it.status() == DynamicObjectSequenceResult.Status.CONFIRMED
        }

        and: "reassignment gives source a new value without inventing disequality"
        def reassignedRead = graph.operations().find {
            it.kind().name() == "FIELD_READ" && it.location().line() == 17
        }
        reassignedRead.reachingDefinitionIds().size() == 1
        !results.any {
            it.target().id() == reassignedRead.id() &&
                it.first().location().line() in [12, 14] &&
                it.status() == DynamicObjectSequenceResult.Status.CONFIRMED
        }
        results.any {
            it.target().id() == reassignedRead.id() &&
                it.first().location().line() in [12, 14] &&
                it.status() == DynamicObjectSequenceResult.Status.POTENTIAL
        }

        and: "independent branches expose only a potential free-to-read order"
        results.any {
            it.sequence() == DynamicObjectSequenceResult.Sequence.FIELD_READ_AFTER_FREE &&
                it.first().location().line() == 20 &&
                it.target().location().line() == 22 &&
                it.status() == DynamicObjectSequenceResult.Status.POTENTIAL
        }

        and: "dead and unsupported operations remain visible without becoming confirmed sequences"
        graph.operations().findAll { it.location().line() in [28, 29] }
            .every { !it.entryReachable() }
        graph.operations().find { it.location().line() == 24 && it.code().startsWith("free") }
            .reason() == "COMPLEX_FREE_ARGUMENT"
        graph.operations().find { it.location().line() == 25 && it.code().contains("->value") }
            .reason() == "COMPLEX_FIELD_BASE"
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "discovers only supported targets and exports a selected free separately"() {
        given:
        def source = Path.of("examples/source/uaf_cell.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def catalog = frontend.discover(new OperationCatalogRequest(source))

        then:
        catalog.candidates()*.kind() == [
            OperationCandidate.Kind.FIELD_READ,
            OperationCandidate.Kind.FIELD_READ,
            OperationCandidate.Kind.FREE,
            OperationCandidate.Kind.FIELD_READ
        ]
        catalog.candidates()*.target()*.location()*.line() == [14, 19, 22, 24]
        catalog.candidates()*.target()*.location()*.column() == [20, 9, 5, 18]
        catalog.candidates().findAll { it instanceof OperationCandidate.FieldRead }
            .collect { [(it as OperationCandidate.FieldRead).baseSymbol(),
                        (it as OperationCandidate.FieldRead).fieldName()] } == [
                ["head", "next"],
                ["second", "value"],
                ["second", "value"]
            ]
        def free = (OperationCandidate.Free) catalog.candidates()[2]
        free.argumentSymbol() == "second"

        when: "the candidate is selected for the existing one-target slice contract"
        def result = frontend.analyze(new SourceAnalysisRequest(source, free.target()))

        then:
        result instanceof SourceAnalysisResult.Success
        def slice = ((SourceAnalysisResult.Success) result).slice()
        slice.target().point() == free.target()
        slice.nodes().count { it.kind() == CpgNode.Kind.TARGET } == 1
        def freeCall = slice.nodes().find { it.kind() == CpgNode.Kind.TARGET }.call()
        freeCall.name() == "free"
        freeCall.kind() == CpgNode.CallKind.FREE

        when: "a discovered field read is selected"
        def fieldRead = catalog.candidates().last()
        def fieldResult = frontend.analyze(
            new SourceAnalysisRequest(source, fieldRead.target()))

        then:
        fieldResult instanceof SourceAnalysisResult.Success
        ((SourceAnalysisResult.Success) fieldResult).slice().target().point() ==
            fieldRead.target()

        when: "field writes are considered on another source"
        def storeSource = Path.of("examples/source/runtime_store_cell.c").toAbsolutePath()
        def storeCatalog = frontend.discover(new OperationCatalogRequest(storeSource))

        then:
        storeCatalog.candidates()*.kind() == [OperationCandidate.Kind.FIELD_READ]
        storeCatalog.candidates()*.target()*.location()*.line() == [15]
        ((OperationCandidate.FieldRead) storeCatalog.candidates().first()).fieldName() == "value"

        when: "a user-defined function named free is considered"
        def userFreeSource = Path.of(
            "src/test/resources/frontend/user_defined_free.c").toAbsolutePath()
        def userFreeCatalog = frontend.discover(new OperationCatalogRequest(userFreeSource))

        then:
        userFreeCatalog.candidates().isEmpty()

        when: "the same function is exported as operation flow"
        def userFreeGraph = frontend.inspect(
            new OperationFlowRequest(userFreeSource, "inspect_user_free"))

        then:
        userFreeGraph.operations().size() == 1
        def userFree = userFreeGraph.operations().first()
        userFree.kind() == OperationFlowGraph.Operation.Kind.FREE
        userFree.support() == OperationFlowGraph.Operation.Support.UNSUPPORTED
        userFree.location().line() == 10
        userFree.reason() == "NON_EXTERNAL_FREE"

        when: "unevaluated, unreachable, and header operations are considered"
        def edgeSource = Path.of(
            "src/test/resources/frontend/discovery_edges.c").toAbsolutePath()
        def edgeCatalog = frontend.discover(new OperationCatalogRequest(edgeSource))

        then:
        edgeCatalog.candidates()*.kind() == [
            OperationCandidate.Kind.FIELD_READ,
            OperationCandidate.Kind.FIELD_READ,
            OperationCandidate.Kind.FREE,
            OperationCandidate.Kind.FREE
        ]
        edgeCatalog.candidates()*.target()*.function() == [
            "inspect_edges",
            "inspect_named_null",
            "inspect_named_null_free",
            "inspect_null_name_free"
        ]
        edgeCatalog.candidates()*.target()*.location()*.line() == [10, 23, 27, 17]
        def edgeRead = (OperationCandidate.FieldRead) edgeCatalog.candidates().first()
        edgeRead.baseSymbol() == "NOT_NULL"
        edgeRead.fieldName() == "value"
        def edgeFree = (OperationCandidate.Free) edgeCatalog.candidates().last()
        edgeFree.argumentSymbol() == "NOT_NULL"
        def namedNullRead = (OperationCandidate.FieldRead) edgeCatalog.candidates()[1]
        namedNullRead.baseSymbol() == "NULL"
        def namedNullFree = (OperationCandidate.Free) edgeCatalog.candidates()[2]
        namedNullFree.argumentSymbol() == "NULL"

        when: "NOT_NULL candidates are exported"
        def edgeReadResult = frontend.analyze(
            new SourceAnalysisRequest(edgeSource, edgeRead.target()))
        def edgeFreeResult = frontend.analyze(
            new SourceAnalysisRequest(edgeSource, edgeFree.target()))
        def namedNullReadResult = frontend.analyze(
            new SourceAnalysisRequest(edgeSource, namedNullRead.target()))
        def namedNullFreeResult = frontend.analyze(
            new SourceAnalysisRequest(edgeSource, namedNullFree.target()))

        then:
        edgeReadResult instanceof SourceAnalysisResult.Success
        edgeFreeResult instanceof SourceAnalysisResult.Success
        namedNullReadResult instanceof SourceAnalysisResult.Success
        namedNullFreeResult instanceof SourceAnalysisResult.Success
        ((SourceAnalysisResult.Success) edgeReadResult).slice().target().point() ==
            edgeRead.target()
        ((SourceAnalysisResult.Success) edgeFreeResult).slice().target().point() ==
            edgeFree.target()
        ((SourceAnalysisResult.Success) namedNullReadResult).slice().target().point() ==
            namedNullRead.target()
        ((SourceAnalysisResult.Success) namedNullFreeResult).slice().target().point() ==
            namedNullFree.target()
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "exports a version 1 slice from an arbitrary struct C source"() {
        given:
        def source = Path.of("examples/source/artifact.c").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(
            source,
            new TargetPoint("inspect_artifact", new SourceLocation(source.toString(), 10, 16))
        ))

        then:
        result instanceof SourceAnalysisResult.Success
        def slice = ((SourceAnalysisResult.Success) result).slice()
        slice.schemaVersion() == 1
        slice.types()*.name() == ["Artifact"]
        slice.types()[0].fields()*.name() == ["payload", "following"]
        slice.method().parameters()*.name() == ["root"]
        slice.nodes()*.kind() == [CpgNode.Kind.CONTROL, CpgNode.Kind.TARGET]
        slice.nodes()[0].expression() instanceof CpgExpression.Binary
        slice.nodes()[0].expression().operator() == CpgExpression.BinaryOperator.NOT_EQUALS
        slice.nodes()[1].fieldAccesses()*.fieldName() == ["payload"]
        slice.edges()*.kind() == [CpgEdge.Kind.CFG, CpgEdge.Kind.CONTROL]
        slice.edges()*.branch() == [
            CpgEdge.BranchPolarity.TRUE,
            CpgEdge.BranchPolarity.TRUE
        ]

        and:
        def structure = new CpgStructureExtractor().extract(slice)
        structure.name() == "Artifact"
        structure.fields() == [
            FieldModel.intField("payload"),
            FieldModel.pointerField("following", "Artifact")
        ]
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "opens a C++17 session and normalizes nullptr without changing schema version 1"() {
        given:
        def source = Path.of(
            "src/test/resources/frontend/cpp_nullptr.cpp").toAbsolutePath()
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result
        def target
        def language
        try (def session = frontend.openSession(source)) {
            language = session.language()
            target = session.discover().candidates().find {
                it.target().function() == "inspect_cpp_nullptr" &&
                    it instanceof OperationCandidate.FieldRead &&
                    it.fieldName() == "value"
            }.target()
            result = session.analyze(target)
        }
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def control = slice.nodes().find { it.kind() == CpgNode.Kind.CONTROL }
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            extracted, structure, ENTRY_POINTERS.resolve(slice, extracted).symbolId())
        def generation = new GeneratedTestDataGenerator().generate(translated)

        then:
        language == SourceLanguage.CXX17
        result instanceof SourceAnalysisResult.Success
        slice.schemaVersion() == 1
        control.expression() instanceof CpgExpression.Binary
        ((CpgExpression.Binary) control.expression()).right() instanceof
            CpgExpression.NullLiteral
        structure.name() == "CppCell"
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Deref("head.value")
        ]
        generation instanceof TestDataGenerationResult.Success
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "extracts and translates an ordered UAF path from a real Joern slice"() {
        given:
        def source = Path.of("examples/source/uaf_cell.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect",
            new SourceLocation(source.toString(), 24, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def path = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            path, structure, ENTRY_POINTERS.resolve(slice, path).symbolId())
        def generation = new GeneratedTestDataGenerator().generate(translated)

        then:
        result instanceof SourceAnalysisResult.Success
        structure.name() == "Cell"
        structure.fields() == [
            FieldModel.intField("value"),
            FieldModel.pointerField("next", "Cell")
        ]

        and:
        path.elements()*.kind() == [
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.POINTER_ASSIGNMENT,
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.DEALLOCATION,
            CpgPathElement.Kind.TARGET
        ]
        path.elements()*.provenance()*.location()*.line() == [11, 14, 16, 19, 22, 24]
        path.elements().findAll { it.kind() == CpgPathElement.Kind.CONTROL_PREDICATE }
            *.branchPolarity() == [
                CpgPathElement.BranchPolarity.FALSE,
                CpgPathElement.BranchPolarity.FALSE,
                CpgPathElement.BranchPolarity.FALSE
            ]
        path.elements()[1].expression() instanceof CpgExpression.Binary
        path.elements()[1].expression().operator() == CpgExpression.BinaryOperator.ASSIGN
        path.elements()[1].definitions()*.name() == ["second"]
        path.elements()[1].uses()*.name() == ["head"]
        path.elements()[4].call().name() == "free"
        path.elements()[4].call().argumentSymbolIds().size() == 1
        path.elements()[4].uses()*.name() == ["second"]
        path.targetNode().expression() instanceof CpgExpression.FieldRef
        path.targetNode().expression().fieldName() == "value"
        path.targetNode().controllingPredicateIds() == [
            path.elements()[0].nodeId(),
            path.elements()[2].nodeId(),
            path.elements()[3].nodeId()
        ]
        path.targetNode().dataDependencyIds() == [path.elements()[1].nodeId()]
        path.targetNode().provenance().location() == target.location()

        and:
        translated.document().entryPointer() == "head"
        translated.document().targetFunction() == "inspect"
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Constraint("second != NULL"),
            new PathOperation.Constraint("second.value == 42"),
            new PathOperation.Free("second"),
            new PathOperation.Deref("second.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance()[5].location().line() == 22
        translated.provenance().findAll {
            it.phase() == OperationPhase.INITIAL_STATE_CONSTRAINT
        }*.operationIndex() == [0]

        and: "backend analysis observes runtime free before the target, not an initial free"
        generation instanceof TestDataGenerationResult.Success
        def generated = ((TestDataGenerationResult.Success) generation).testData()
        def mapping = ((TestDataGenerationResult.Success) generation).mapping()
        mapping.status() == ResultStatus.VIOLATION
        mapping.violationKind() == ViolationKind.USE_AFTER_FREE
        mapping.terminalOperationIndex() == 6
        generated.objects()*.id() == ["object_1", "object_2"]
        ((GeneratedTestData.ObjectReference) generated.root()).objectId() == "object_1"
        ((GeneratedTestData.ObjectReference) generated.objects()[0]
            .pointerFields()["next"]).objectId() == "object_2"
        generated.objects()[1].scalarFields()["value"].value() == 42
        generated.metadata().replayStatus() == ResultStatus.VIOLATION
        generated.metadata().witnessPseudoAddresses().keySet() ==
            ["object_1", "object_2"] as Set
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null &&
        Files.isExecutable(Path.of("/usr/bin/clang")) })
    def "translates a fully supported guarded source path for AddressMapper"() {
        given:
        def source = Path.of("examples/source/guarded_cell.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect_guarded",
            new SourceLocation(source.toString(), 19, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            extracted, structure, ENTRY_POINTERS.resolve(slice, extracted).symbolId())
        def generation = new GeneratedTestDataGenerator().generate(translated)
        def prepared = new SourceTargetBatchOrchestrator().process(
            new JoernSliceBatchResult([
                new JoernSliceBatchResult.Success(target, slice)
            ]))
        def executed = new SourceTargetExecutionOrchestrator().process(prepared)
            .entries().first()

        then:
        result instanceof SourceAnalysisResult.Success
        extracted.elements()*.provenance()*.location()*.line() == [10, 13, 16, 19]
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Constraint("head.next != NULL"),
            new PathOperation.Constraint("head.value == 7"),
            new PathOperation.Deref("head.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance()*.location()*.line() == [10, 13, 16, 19]

        and:
        generation instanceof TestDataGenerationResult.Success
        def generated = ((TestDataGenerationResult.Success) generation).testData()
        def mapping = ((TestDataGenerationResult.Success) generation).mapping()
        mapping.status() == ResultStatus.SAFE
        mapping.env()["head"] != null
        mapping.pointerLinks()[mapping.env()["head"]]["next"] != null
        mapping.numericValues()[mapping.env()["head"]]["value"] == 7
        generated.objects()*.id() == ["object_1", "object_2"]
        generated.objects()[0].scalarFields()["value"].value() == 7

        and: "the batch execution reaches the selected operation without proving the full path"
        executed.preparationStatus() == SourceTargetBatchResult.Status.GENERATED
        executed.execution().status() == ExecutableTestResult.Status.TARGET_REACHED
        executed.target() == target
        executed.targetReachStatus() == SourceTargetExecutionResult.TargetReachStatus.REACHED
        executed.pathVerificationStatus() ==
            SourceTargetExecutionResult.PathVerificationStatus.PATH_NOT_VERIFIED
        executed.sanitizerStatus() ==
            SourceTargetExecutionResult.SanitizerStatus.NOT_REPORTED
        executed.diagnosticCorrelation() ==
            SourceTargetExecutionResult.DiagnosticCorrelation.NO_DIAGNOSTIC
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "materializes a concrete two-object chain from a real source path"() {
        given:
        def source = Path.of("examples/source/guarded_chain.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect_chain",
            new SourceLocation(source.toString(), 20, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            extracted, structure, ENTRY_POINTERS.resolve(slice, extracted).symbolId())
        def generation = new GeneratedTestDataGenerator().generate(translated)

        then:
        result instanceof SourceAnalysisResult.Success
        generation instanceof TestDataGenerationResult.Success
        def success = (TestDataGenerationResult.Success) generation
        success.mapping().status() == ResultStatus.SAFE
        success.testData().objects()*.id() == ["object_1", "object_2"]
        def root = success.testData().objects()[0]
        def second = success.testData().objects()[1]
        ((GeneratedTestData.ObjectReference) root.pointerFields()["next"]).objectId() ==
            "object_2"
        second.scalarFields()["value"].value() == 42
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "declares the local pointer of a real source path before its first definition"() {
        given:
        def source = Path.of("examples/source/guarded_chain.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect_chain",
            new SourceLocation(source.toString(), 20, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def path = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            path, structure, ENTRY_POINTERS.resolve(slice, path).symbolId())

        then:
        result instanceof SourceAnalysisResult.Success
        path.elements()*.kind() == [
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.POINTER_ASSIGNMENT,
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.TARGET
        ]
        path.elements()*.provenance()*.location()*.line() == [10, 13, 14, 17, 20]
        def declarationId = path.elements()[1].definitions()*.declarationId().first()
        declarationId.startsWith("node:")
        declarationId != path.elements()[1].nodeId()

        and:
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Declare("second", new PointerValue.UnknownPtr()),
            new PathOperation.Assign("second", "head.next"),
            new PathOperation.Constraint("second != NULL"),
            new PathOperation.Constraint("second.value == 42"),
            new PathOperation.Deref("second.value")
        ]
        translated.provenance()*.operationIndex() == [0, 1, 2, 3, 4, 5]
        translated.provenance()*.phase() == [
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance()*.location()*.line() == [10, 13, 13, 14, 17, 20]
        translated.provenance()*.cpgNodeIds() == [
            [path.elements()[0].nodeId()],
            [declarationId, path.elements()[1].nodeId()],
            [path.elements()[1].nodeId()],
            [path.elements()[2].nodeId()],
            [path.elements()[3].nodeId()],
            [path.elements()[4].nodeId()]
        ]

        and:
        def declaration = translated.provenance()[1]
        declaration.function() == "inspect_chain"
        declaration.code() == "second = head->next"
        declaration.location() == translated.provenance()[2].location()
        declaration.explanation() ==
            "declaration of local pointer 'second' before ${path.elements()[1].nodeId()}, initialized by it"
        translated.provenance()*.explanation().findAll {
            it.startsWith("declaration of local pointer")
        } == [declaration.explanation()]
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "reports UNSAT for a contradictory real source path"() {
        given:
        def source = Path.of("examples/source/unsat_cell.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect_unsat",
            new SourceLocation(source.toString(), 16, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            extracted, structure, ENTRY_POINTERS.resolve(slice, extracted).symbolId())
        def generation = new GeneratedTestDataGenerator().generate(translated)

        then:
        result instanceof SourceAnalysisResult.Success
        generation instanceof TestDataGenerationResult.Failure
        generation.status() == TestDataGenerationResult.Status.UNSAT
        generation.reasonCode() == "INFEASIBLE_PATH"
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "translates a real runtime field store as a sequential heap update"() {
        given:
        def source = Path.of("examples/source/runtime_store_cell.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect_store",
            new SourceLocation(source.toString(), 15, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice, target)
        def translated = new CpgToPathTranslator().translate(
            extracted, structure, ENTRY_POINTERS.resolve(slice, extracted).symbolId())
        def generation = new GeneratedTestDataGenerator().generate(translated)

        then:
        result instanceof SourceAnalysisResult.Success
        extracted.elements()*.kind() == [
            CpgPathElement.Kind.CONTROL_PREDICATE,
            CpgPathElement.Kind.FIELD_WRITE,
            CpgPathElement.Kind.TARGET
        ]
        extracted.elements()[1].fieldAccesses()*.access() == [CpgNode.AccessKind.WRITE]
        translated.document().operations() == [
            new PathOperation.Constraint("head != NULL"),
            new PathOperation.Assign("head.next", "head"),
            new PathOperation.Deref("head.value")
        ]
        translated.provenance()*.phase() == [
            OperationPhase.INITIAL_STATE_CONSTRAINT,
            OperationPhase.RUNTIME_PATH_OPERATION,
            OperationPhase.TARGET_OPERATION
        ]
        translated.provenance()*.location()*.line() == [10, 13, 15]

        and: "the entry structure does not contain the stored link"
        generation instanceof TestDataGenerationResult.Success
        def success = (TestDataGenerationResult.Success) generation
        success.mapping().status() == ResultStatus.SAFE
        success.mapping().inputStructure()[1].pointerFields() == [:]
        success.mapping().object(1).pointerFields() == [next: new PointerValue.KnownPtr(1)]
        success.testData().objects()*.id() == ["object_1"]
        success.testData().objects()[0].pointerFields()["next"] ==
            new GeneratedTestData.NullPointer(GeneratedTestData.ValueOrigin.UNCONSTRAINED_DEFAULT)
    }

    @Requires({ System.getProperty("heapmapper.joern.cli") != null })
    def "rejects a real runtime allocation before heap materialization"() {
        given:
        def source = Path.of("examples/source/runtime_alloc_cell.c").toAbsolutePath()
        def target = new TargetPoint(
            "inspect_alloc",
            new SourceLocation(source.toString(), 15, 18)
        )
        def frontend = new JoernSourceFrontend(
            Path.of(System.getProperty("heapmapper.joern.cli"))
        )

        when:
        def result = frontend.analyze(new SourceAnalysisRequest(source, target))
        def slice = ((SourceAnalysisResult.Success) result).slice()
        def structure = new CpgStructureExtractor().extract(slice)
        def extracted = new CpgPathExtractor().extract(slice, target)
        new CpgToPathTranslator().translate(
            extracted, structure, ENTRY_POINTERS.resolve(slice, extracted).symbolId())

        then:
        result instanceof SourceAnalysisResult.Success
        def error = thrown(UnsupportedCpgTranslationException)
        error.reason() == UnsupportedCpgTranslationException.Reason.UNSUPPORTED_MEMORY_OPERATION
    }

}
