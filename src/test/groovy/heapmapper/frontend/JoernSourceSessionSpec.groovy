package heapmapper.frontend

import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.pipeline.SourceTargetBatchOrchestrator
import heapmapper.pipeline.SourceTargetBatchResult
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class JoernSourceSessionSpec extends Specification {

    Path temporaryDirectory

    def setup() {
        temporaryDirectory = Files.createTempDirectory("heap-mapper-session-test-")
    }

    def cleanup() {
        if (temporaryDirectory != null && Files.exists(temporaryDirectory)) {
            Files.walk(temporaryDirectory)
                .sorted(Comparator.reverseOrder())
                .forEach(Files::deleteIfExists)
        }
    }

    def "builds one CPG and reuses it for discovery flow and independent slices"() {
        given:
        def source = source("one.c", "void inspect(void *root) {}\n")
        def fixtures = fixtures(source, "inspect", [10, 20])
        def parseInvocations = temporaryDirectory.resolve("parse-invocations.txt")
        def exportCpgs = temporaryDirectory.resolve("export-cpgs.txt")
        def frontend = frontend(fixtures, parseInvocations, exportCpgs)
        JoernSourceSession session = frontend.openSession(source)
        def workspace = session.workspace()
        def cpg = session.cpg()

        when:
        def catalog1 = session.discover()
        def catalog2 = session.discover()
        def flow1 = session.inspect("inspect")
        def flow2 = session.inspect("inspect")
        def first = session.analyze(target(source, "inspect", 10))
        def second = session.analyze(target(source, "inspect", 20))
        def repeated = session.analyze(target(source, "inspect", 10))
        def metrics = session.metrics()

        then:
        session.language() == SourceLanguage.C
        catalog1 == catalog2
        flow1 == flow2
        first instanceof SourceAnalysisResult.Success
        second instanceof SourceAnalysisResult.Success
        repeated == first
        Files.readAllLines(parseInvocations).count { it == "--output" } == 1
        Files.readAllLines(parseInvocations).takeRight(2) == ["--language", "c"]
        Files.readAllLines(exportCpgs).size() == 7
        Files.readAllLines(exportCpgs).every { it == cpg.toString() }
        metrics.cpgBuildTime().toNanos() >= 0
        metrics.exports()*.kind() == [
            JoernSessionMetrics.ExportKind.DISCOVERY,
            JoernSessionMetrics.ExportKind.DISCOVERY,
            JoernSessionMetrics.ExportKind.OPERATION_FLOW,
            JoernSessionMetrics.ExportKind.OPERATION_FLOW,
            JoernSessionMetrics.ExportKind.TARGET_SLICE,
            JoernSessionMetrics.ExportKind.TARGET_SLICE,
            JoernSessionMetrics.ExportKind.TARGET_SLICE
        ]
        metrics.exports()*.outcome().unique() == [JoernSessionMetrics.Outcome.SUCCESS]

        when:
        session.close()
        session.close()

        then:
        session.isClosed()
        !Files.exists(workspace)

        when:
        session.discover()

        then:
        thrown(IllegalStateException)

        cleanup:
        if (session != null && !session.isClosed()) session.close()
    }

    def "maps multiple original files to one CPG and exports each target independently"() {
        given:
        def firstSource = source("first.c", "void first(void *root) {}\n")
        def secondSource = source("second.c", "void second(void *root) {}\n")
        def fixtureDirectory = temporaryDirectory.resolve("fixtures")
        Files.createDirectory(fixtureDirectory)
        Files.writeString(fixtureDirectory.resolve("catalog.json"), catalogJson())
        Files.writeString(fixtureDirectory.resolve("flow.json"), flowJson(firstSource, "first"))
        Files.writeString(fixtureDirectory.resolve("slice-10.json"),
            sliceJson(firstSource, "first", 10))
        Files.writeString(fixtureDirectory.resolve("slice-20.json"),
            sliceJson(secondSource, "second", 20))
        def parseInvocations = temporaryDirectory.resolve("multi-parse.txt")
        def exportCpgs = temporaryDirectory.resolve("multi-cpgs.txt")
        def sourceArguments = temporaryDirectory.resolve("source-arguments.txt")
        def frontend = frontend(
            fixtureDirectory, parseInvocations, exportCpgs, sourceArguments)

        when:
        JoernSourceSession session = frontend.openSession([secondSource, firstSource])
        def cpg = session.cpg()
        def first = session.analyze(firstSource, target(firstSource, "first", 10))
        def second = session.analyze(secondSource, target(secondSource, "second", 20))

        then:
        session.language() == SourceLanguage.C
        session.sources() == [firstSource, secondSource]
        first instanceof SourceAnalysisResult.Success
        second instanceof SourceAnalysisResult.Success
        Files.readAllLines(parseInvocations).count { it == "--output" } == 1
        Files.readAllLines(exportCpgs) == [cpg.toString(), cpg.toString()]
        def mappings = Files.readAllLines(sourceArguments)
        mappings.any { it.contains("sourceFile=${firstSource}") && it.contains("first.c") }
        mappings.any { it.contains("sourceFile=${secondSource}") && it.contains("second.c") }

        cleanup:
        session?.close()
    }

    def "rejects an unsupported extension before running Joern"() {
        given:
        def invalid = source("invalid.txt", "not source code\n")
        def parseInvocations = temporaryDirectory.resolve("invalid-parse.txt")
        def frontend = frontend(
            temporaryDirectory,
            parseInvocations,
            temporaryDirectory.resolve("invalid-cpgs.txt"))

        when:
        frontend.openSession(invalid)

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("unsupported source extension '.txt'")
        !Files.exists(parseInvocations)
    }

    def "rejects a mixed source session before running Joern"() {
        given:
        def cSource = source("first.c", "void first(void) {}\n")
        def cppSource = source("second.cpp", "void second() {}\n")
        def parseInvocations = temporaryDirectory.resolve("mixed-parse.txt")
        def frontend = frontend(
            temporaryDirectory,
            parseInvocations,
            temporaryDirectory.resolve("mixed-cpgs.txt"))

        when:
        frontend.openSession([cSource, cppSource])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("mixed source languages are unsupported in one Joern session")
        error.message.contains("is CXX17")
        !Files.exists(parseInvocations)
    }

    def "does not invoke C++ eligibility validation for a C session"() {
        given:
        def source = source("c-regression.c", "void inspect(void *root) {}\n")
        def fixtures = fixtures(source, "inspect", [10])
        def calls = new AtomicInteger()
        Cxx17EligibilityValidator validator = { Path ignored ->
            calls.incrementAndGet()
            throw new AssertionError("C source must bypass C++ eligibility validation")
        }
        def frontend = frontend(
            fixtures,
            temporaryDirectory.resolve("c-regression-parse.txt"),
            temporaryDirectory.resolve("c-regression-cpgs.txt"),
            null,
            validator)
        JoernSourceSession session = frontend.openSession(source)

        when:
        def result = session.analyze(target(source, "inspect", 10))

        then:
        result instanceof SourceAnalysisResult.Success
        calls.get() == 0

        cleanup:
        session?.close()
    }

    def "runs C++ eligibility once and reuses an unsupported result for every target"() {
        given:
        def source = source("ineligible.cpp", '''
            struct Cell { int value; Cell *next; Cell() : value(0), next(nullptr) {} };
            void inspect(Cell *root) { (void)root; }
        '''.stripIndent())
        def fixtures = fixtures(source, "inspect", [10, 20])
        def parseInvocations = temporaryDirectory.resolve("ineligible-parse.txt")
        def exportCpgs = temporaryDirectory.resolve("ineligible-cpgs.txt")
        def calls = new AtomicInteger()
        Cxx17EligibilityValidator validator = new Cxx17EligibilityValidator() {
            @Override
            Cxx17EligibilityValidator.TranslationUnit validate(Path validatedSource) {
                assert validatedSource == source
                calls.incrementAndGet()
                return { String function ->
                    assert function == "inspect"
                    new Cxx17EligibilityValidator.Unsupported(
                        Cxx17EligibilityValidator.Reason.USER_CONSTRUCTOR_UNSUPPORTED,
                        "root struct Cell has a user-declared constructor")
                }
            }
        }
        def frontend = frontend(
            fixtures, parseInvocations, exportCpgs, null, validator)
        JoernSourceSession session = frontend.openSession(source)

        when:
        def batch = session.analyzeAll([
            target(source, "inspect", 10),
            target(source, "inspect", 20)
        ])
        def prepared = new SourceTargetBatchOrchestrator().process(batch)

        then:
        calls.get() == 1
        batch.entries()*.class.unique() == [JoernSliceBatchResult.Failure]
        batch.entries()*.kind().unique() == [JoernSliceBatchResult.FailureKind.UNSUPPORTED]
        batch.entries()*.reasonCode().unique() == ["USER_CONSTRUCTOR_UNSUPPORTED"]
        prepared.entries()*.status().unique() == [SourceTargetBatchResult.Status.UNSUPPORTED]
        !Files.exists(exportCpgs)
        session.metrics().exports().isEmpty()

        cleanup:
        session?.close()
    }

    def "rejects a changed source without exporting from the stale CPG"() {
        given:
        def source = source("stale.c", "void inspect(void *root) {}\n")
        def fixtures = fixtures(source, "inspect", [10])
        def parseInvocations = temporaryDirectory.resolve("stale-parse.txt")
        def exportCpgs = temporaryDirectory.resolve("stale-cpgs.txt")
        def frontend = frontend(fixtures, parseInvocations, exportCpgs)
        JoernSourceSession session = frontend.openSession(source)
        Files.writeString(source, "void inspect(void *root) { (void) root; }\n")

        when:
        session.analyze(target(source, "inspect", 10))

        then:
        def error = thrown(IOException)
        error.message == "source files changed after the CPG was built"
        !Files.exists(exportCpgs)
        session.metrics().exports().isEmpty()

        when:
        session.discover()

        then:
        def stale = thrown(IOException)
        stale.message == "Joern source session is stale"

        cleanup:
        session?.close()
    }

    def "batch export deduplicates targets and continues after one failed slice"() {
        given:
        def source = source("batch.c", "void inspect(void *root) {}\n")
        def fixtures = fixtures(source, "inspect", [10, 20])
        def parseInvocations = temporaryDirectory.resolve("batch-parse.txt")
        def exportCpgs = temporaryDirectory.resolve("batch-cpgs.txt")
        def frontend = frontend(fixtures, parseInvocations, exportCpgs)
        JoernSourceSession session = frontend.openSession(source)

        when:
        def batch = session.analyzeAll([
            target(source, "inspect", 20),
            target(source, "inspect", 15),
            target(source, "inspect", 10),
            target(source, "inspect", 10)
        ])

        then:
        batch.entries()*.target()*.location()*.line() == [10, 15, 20]
        batch.entries()*.class == [
            JoernSliceBatchResult.Success,
            JoernSliceBatchResult.Failure,
            JoernSliceBatchResult.Success
        ]
        ((JoernSliceBatchResult.Failure) batch.entries()[1]).reasonCode() == "EXPORT_FAILED"
        Files.readAllLines(exportCpgs).size() == 3
        session.metrics().exports()*.outcome() == [
            JoernSessionMetrics.Outcome.SUCCESS,
            JoernSessionMetrics.Outcome.FAILURE,
            JoernSessionMetrics.Outcome.SUCCESS
        ]

        cleanup:
        session?.close()
    }

    def "preserves legacy wildcard target columns"() {
        given:
        def source = source("wildcard.c", "void inspect(void *root) {}\n")
        def fixtures = fixtures(source, "inspect", [10])
        def frontend = frontend(
            fixtures,
            temporaryDirectory.resolve("wildcard-parse.txt"),
            temporaryDirectory.resolve("wildcard-cpgs.txt"))
        JoernSourceSession session = frontend.openSession(source)
        def target = new TargetPoint(
            "inspect", new SourceLocation(source.toString(), 10, null))

        when:
        def result = session.analyze(source, target)
        def batch = session.analyzeAll([target])

        then:
        result instanceof SourceAnalysisResult.Success
        ((SourceAnalysisResult.Success) result).slice().target().point().location().column() == 5
        batch.entries().first() instanceof JoernSliceBatchResult.Success

        cleanup:
        session?.close()
    }

    private Path source(String name, String contents) {
        def path = temporaryDirectory.resolve(name).toAbsolutePath().normalize()
        Files.writeString(path, contents)
        path
    }

    private Path fixtures(Path source, String function, List<Integer> lines) {
        def directory = temporaryDirectory.resolve("fixtures-${source.fileName}")
        Files.createDirectory(directory)
        Files.writeString(directory.resolve("catalog.json"), catalogJson())
        Files.writeString(directory.resolve("flow.json"), flowJson(source, function))
        lines.each { line ->
            Files.writeString(
                directory.resolve("slice-${line}.json"), sliceJson(source, function, line))
        }
        directory
    }

    private JoernSourceFrontend frontend(
        Path fixtures,
        Path parseInvocations,
        Path exportCpgs,
        Path sourceArguments = null,
        Cxx17EligibilityValidator eligibilityValidator = null
    ) {
        def joernParse = executable("joern-parse-${parseInvocations.fileName}", """#!/bin/sh
            set -eu
            output=""
            printf '%s\\n' "\$@" >> '${parseInvocations}'
            while [ "\$#" -gt 0 ]; do
              if [ "\$1" = "--output" ]; then
                shift
                output="\$1"
              fi
              shift
            done
            printf 'fake cpg\\n' > "\$output"
        """.stripIndent())
        def sourceLog = sourceArguments == null ? "/dev/null" : sourceArguments.toString()
        def joern = executable("joern-${exportCpgs.fileName}", """#!/bin/sh
            set -eu
            cpg="\$1"
            output=""
            script=""
            target_line=""
            source_file=""
            cpg_source=""
            printf '%s\\n' "\$cpg" >> '${exportCpgs}'
            for argument in "\$@"; do
              case "\$argument" in
                *.sc) script="\$argument" ;;
                outputFile=*) output="\${argument#outputFile=}" ;;
                targetLine=*) target_line="\${argument#targetLine=}" ;;
                sourceFile=*) source_file="\${argument#sourceFile=}" ;;
                cpgSourceFile=*) cpg_source="\${argument#cpgSourceFile=}" ;;
              esac
            done
            printf 'sourceFile=%s cpgSourceFile=%s\\n' "\$source_file" "\$cpg_source" >> '${sourceLog}'
            case "\$script" in
              *discover-operation-candidates.sc) cp '${fixtures}/catalog.json' "\$output" ;;
              *export-operation-flow.sc) cp '${fixtures}/flow.json' "\$output" ;;
              *export-cpg-slice.sc) cp '${fixtures}/slice-'"\$target_line"'.json' "\$output" ;;
              *) exit 91 ;;
            esac
        """.stripIndent())
        eligibilityValidator == null
            ? new JoernSourceFrontend(joernParse, joern, Duration.ofSeconds(5))
            : new JoernSourceFrontend(
                joernParse, joern, Duration.ofSeconds(5), eligibilityValidator)
    }

    private Path executable(String name, String contents) {
        def path = temporaryDirectory.resolve(name)
        Files.writeString(path, contents)
        assert path.toFile().setExecutable(true)
        path
    }

    private static TargetPoint target(Path source, String function, int line) {
        new TargetPoint(function, new SourceLocation(source.toString(), line, 5))
    }

    private static String catalogJson() {
        '{"schema_version":1,"candidates":[]}'
    }

    private static String flowJson(Path source, String function) {
        """
        {
          "schema_version": 1,
          "source_file": "${source}",
          "method": {
            "id": "method:${function}", "name": "${function}", "full_name": "${function}",
            "location": {"file": "${source}", "line": 1, "column": 1},
            "entry_id": "cfg:entry", "exit_id": "cfg:exit"
          },
          "symbols": [], "definitions": [], "operations": [],
          "cfg_edges": [{"source_id":"cfg:entry","target_id":"cfg:exit","branch":"NONE"}]
        }
        """.stripIndent()
    }

    private static String sliceJson(Path source, String function, int line) {
        """
        {
          "schema_version": 1,
          "target": {
            "function": "${function}",
            "location": {"file": "${source}", "line": ${line}, "column": 5},
            "node_id": "node:target"
          },
          "method": {
            "id": "method:${function}", "name": "${function}", "full_name": "${function}",
            "return_type_id": "builtin:void",
            "location": {"file": "${source}", "line": 1, "column": 1},
            "parameters": [{
              "id": "parameter:root", "name": "root", "type_id": "type:Cell",
              "pointer_depth": 1, "index": 0,
              "location": {"file": "${source}", "line": 1, "column": 14}
            }]
          },
          "types": [],
          "nodes": [{
            "id": "node:target", "kind": "TARGET", "code": "free(root)",
            "type_id": null,
            "location": {"file": "${source}", "line": ${line}, "column": 5},
            "definitions": [],
            "uses": [{
              "id": "symbol:root", "declaration_id": "parameter:root", "name": "root",
              "type_id": "type:Cell", "pointer_depth": 1
            }],
            "field_accesses": [], "expression": null,
            "call": {
              "name": "free", "full_name": "free", "kind": "FREE",
              "argument_symbol_ids": ["symbol:root"]
            }
          }],
          "edges": []
        }
        """.stripIndent()
    }
}
