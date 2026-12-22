package heapmapper

import com.fasterxml.jackson.databind.ObjectMapper
import spock.lang.Requires
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class SourceReportSpec extends Specification {
    @TempDir Path temp
    def json = new ObjectMapper()

    @Requires({ System.getProperty('heapmapper.joern.cli') != null && Files.isExecutable(Path.of('/usr/bin/clang')) })
    def 'a source report outlives the generator and binds a separately supplied C++ file'() {
        given:
        def source = Files.copy(Path.of('src/test/resources/frontend/cpp_nullptr.cpp'), temp.resolve('input.cpp'))
        def output = temp.resolve('observations')

        when:
        def generate = cli(['analyze-source', source, '--execute', '--output-dir', output,
                            '--joern-cli', System.getProperty('heapmapper.joern.cli')])
        def persisted = json.readTree(output.resolve('report.json').toFile())

        then:
        generate.code == 0
        persisted == generate.result
        persisted.report_storage.status.asText() == 'SAVED'
        persisted.compile_standard.asText() == 'c++17'
        persisted.targets[0].preparation.status.asText() == 'GENERATED'
        persisted.targets[0].execution.stage_outcome.asText() == 'TARGET_REACHED'
        persisted.targets[0].execution.expected_class_match.asText() == 'NOT_EVALUATED'

        when: 'the generator process has exited and the same content is moved'
        def moved = Files.move(source, temp.resolve('copy.cpp'))
        def verify = cli(['verify-source', output.resolve('report.json'), moved])

        then:
        verify.code == 0
        verify.result.source_integrity.asText() == 'MATCH'
    }

    def 'verification separates missing, changed and invalid inputs'() {
        given:
        def report = temp.resolve('report.json')
        def source = temp.resolve('source.c')
        Files.writeString(source, 'original')
        AnalyzeSourceCommand.saveReport([command: 'analyze-source', source_sha256: SourceDigest.sha256(source)], temp)

        when:
        if (condition == 'changed') Files.writeString(source, 'different')
        if (condition == 'missing') Files.delete(source)
        if (condition == 'invalid') Files.writeString(report, '{}')
        def result = cli(['verify-source', report, source])

        then:
        result.code == 1
        result.result.source_integrity.asText() == expected

        where:
        condition | expected
        'changed' | 'MISMATCH'
        'missing' | 'SOURCE_MISSING'
        'invalid' | 'REPORT_ERROR'
    }

    def 'publishing another report does not overwrite the previous observation'() {
        given:
        AnalyzeSourceCommand.saveReport([run: 1], temp)

        when:
        AnalyzeSourceCommand.saveReport([run: 2], temp)

        then:
        thrown(java.nio.file.FileAlreadyExistsException)
        json.readTree(temp.resolve('report.json').toFile()).run.asInt() == 1
    }

    @Requires({ System.getProperty('heapmapper.joern.cli') != null && Files.isExecutable(Path.of('/usr/bin/clang')) })
    def 'a copied clean #ext bundle builds and runs after generator exit'() {
        given:
        def src = Files.copy(Path.of(fixture), temp.resolve("input.$ext"))
        def out = temp.resolve('observations')

        when:
        def generation = cli(['analyze-source', src, '--joern-cli', System.getProperty('heapmapper.joern.cli'),
                              '--execute', '--output-dir', out])
        def selected = generation.result.targets.find { it.line.asInt() == line }

        then:
        generation.code == 0
        selected.preparation.status.asText() == 'GENERATED'
        selected.artifacts.status.asText() == 'SAVED'
        selected.execution.stage_outcome.asText() == 'TARGET_REACHED'

        when:
        def original = out.resolve(selected.artifacts.directory.asText())
        def copy = Files.createDirectory(temp.resolve('relocated'))
        Files.list(original).withCloseable { files -> files.forEach { Files.copy(it, copy.resolve(it.fileName)) } }
        Files.delete(src)
        assert out.toFile().deleteDir()
        def metadata = json.readTree(copy.resolve('metadata.json').toFile())
        def data = json.readTree(copy.resolve('test-data.json').toFile())
        def harness = Files.readString(copy.resolve("harness.$ext"))

        then:
        !Files.exists(out)
        metadata.compilation_status.asText() == 'SUCCEEDED'
        metadata.execution_status.asText() == 'COMPLETED'
        metadata.stage_outcome.asText() == 'TARGET_REACHED'
        metadata.sha256.fields().every { e -> SourceDigest.sha256(copy.resolve(e.key)) == e.value.asText() }
        metadata.sha256.get("source.$ext").asText() == generation.result.source_sha256.asText()
        data.root.asText() == data.objects[0].id.asText()
        data.objects.size() == count
        data.objects[0].integers.value.asInt() == value
        count == 1 ? data.objects[0].pointers.next.isNull() : data.objects[0].pointers.next.asText() == data.objects[1].id.asText()
        !data.has('metadata')
        harness.contains("#include \"instrumented.$ext\"")
        !harness.contains('heap-mapper-executable-')

        when:
        def args = metadata.compile_argv.collect { it.asText() }
        def compilation = external(copy, args, [:])
        def runtime = external(copy, ['./test-program'], [ASAN_OPTIONS: metadata.runtime_environment.ASAN_OPTIONS.asText()])

        then:
        compilation.code == 0
        runtime.code == 0
        runtime.stdout == expectedOut
        runtime.stderr.readLines().size() == 1
        runtime.stderr.startsWith('HEAP_MAPPER_SOURCE_TARGET_REACHED:')

        when: 'replay starts another JVM with no Joern and a deliberately wrong prior observation'
        metadata.put('stage_outcome', 'TIMEOUT')
        metadata.put('compilation_status', 'FAILED')
        metadata.putArray('compile_argv').add('/nonexistent/recorded-compiler')
        json.writeValue(copy.resolve('metadata.json').toFile(), metadata)
        Files.writeString(copy.resolve('test-program'), '#!/bin/sh\nexit 99\n')
        def before = directoryHashes(copy)
        def replayOut = temp.resolve('replay')
        def rerun = cli(['replay', copy, '--output-dir', replayOut], [PATH:'/usr/bin:/bin'])

        then:
        rerun.code == 0
        json.readTree(replayOut.resolve('replay-report.json').toFile()) == rerun.result
        rerun.result.target_reached.asBoolean()
        rerun.result.outcome.asText() == 'TARGET_REACHED'
        Files.readString(replayOut.resolve('execution.stdout.log')) == expectedOut
        directoryHashes(copy) == before

        when: 'a separate validator JVM reads just the exported graph'
        def validation = cli(['validate-graph', copy.resolve('test-data.json'),
                              '--requirements', 'docs/experiment-input-list.json', '--output-dir', temp.resolve('validation')])

        then:
        validation.code == 0
        validation.result.representation.status.asText() == 'VALID'
        validation.result.task.status.asText() == 'VALID'
        validation.result.facts.reachable.asInt() == count

        where:
        ext   | fixture                                      | line | count | value | expectedOut
        'c'   | 'examples/source/guarded_cell.c'              | 19   | 2     | 7     | '7'
        'cpp' | 'src/test/resources/frontend/cpp_nullptr.cpp' | 10   | 1     | 0     | ''
    }

    @Requires({ System.getProperty('heapmapper.joern.cli') != null && Files.isExecutable(Path.of('/usr/bin/clang')) })
    def 'a pre-existing targets link stops the build and retains the workspace and recovery copy'() {
        given:
        def out = Files.createDirectory(temp.resolve('output'))
        def elsewhere = Files.createDirectory(temp.resolve('elsewhere'))
        Files.createSymbolicLink(out.resolve('targets'), elsewhere)

        when:
        def result = cli(['analyze-source', 'src/test/resources/frontend/cpp_nullptr.cpp', '--execute',
                          '--output-dir', out, '--joern-cli', System.getProperty('heapmapper.joern.cli')])
        def target = json.readTree(out.resolve('report.json').toFile()).targets[0]

        then:
        result.code == 1
        target.preparation.status.asText() == 'GENERATED'
        target.execution.stage_outcome.asText() == 'ARTIFACT_EXPORT_FAILED'
        target.execution.compilation.asText() == 'NOT_ATTEMPTED'
        target.execution.run.asText() == 'NOT_ATTEMPTED'
        Files.isRegularFile(Path.of(target.artifacts.retained_workspace.asText(), 'harness.cpp'))
        target.artifacts.status.asText() == 'FAILED'
        target.artifacts.test_data.asText() == 'NOT_SAVED'
        Files.list(elsewhere).withCloseable { it.count() } == 0
        target.artifacts.recovery_status.asText() == 'SAVED'
        def fallback = Path.of(target.artifacts.recovery_directory.asText())
        fallback.parent == temp
        def metadata = json.readTree(fallback.resolve('metadata.json').toFile())
        metadata.sha256.fieldNames().toSet() == ['source.cpp', 'instrumented.cpp', 'harness.cpp', 'test-data.json'] as Set
        metadata.sha256.fields().every { e -> SourceDigest.sha256(fallback.resolve(e.key)) == e.value.asText() }

        when: 'the fallback outlives the generator and builds in a new location'
        def moved = Files.move(fallback, temp.resolve('recovered'))
        def built = external(moved, metadata.compile_argv.collect { it.asText() }, [:])

        then:
        built.code == 0
        def rerun = external(moved, ['./test-program'], [ASAN_OPTIONS: metadata.runtime_environment.ASAN_OPTIONS.asText()])
        rerun.code == 0
        rerun.stderr.strip() ==~ /HEAP_MAPPER_SOURCE_TARGET_REACHED:[0-9a-f]{32}/
    }

    private Map external(Path cwd, List<String> args, Map<String, String> env) {
        def stdout = Files.createTempFile(temp, 'out-', '.log')
        def stderr = Files.createTempFile(temp, 'err-', '.log')
        def pb = new ProcessBuilder(args).directory(cwd.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        pb.environment().putAll(env)
        def p = pb.start()
        try {
            assert p.waitFor(30, TimeUnit.SECONDS)
            return [code: p.exitValue(), stdout: Files.readString(stdout), stderr: Files.readString(stderr)]
        } finally {
            if (p.alive) p.destroyForcibly()
        }
    }

    @Requires({ System.getProperty('heapmapper.joern.cli') != null && Files.isExecutable(Path.of('/usr/bin/clang')) })
    def 'control graph survives #scenario without an executable bundle'() {
        given:
        def out = temp.resolve('observations')
        def args = ['analyze-source', fixture, '--output-dir', out,
                    '--joern-cli', System.getProperty('heapmapper.joern.cli')]
        if (execute) args << '--execute'

        when:
        def generation = cli(args)
        def target = json.readTree(out.resolve('report.json').toFile()).targets[0]

        then:
        generation.code == 0
        target.preparation.status.asText() == 'GENERATED'
        target.artifacts.status.asText() == 'GRAPH_ONLY'
        target.artifacts.test_data.asText() == 'SAVED'
        target.artifacts.harness.asText() == 'NOT_SAVED'
        target.artifacts.harness_preparation.asText() == preparation
        execute ? target.execution.stage_outcome.asText() == outcome : target.execution.isNull()
        def dir = out.resolve(target.artifacts.directory.asText())
        def data = dir.resolve('test-data.json')
        target.artifacts.test_data_sha256.asText() == SourceDigest.sha256(data)
        target.artifacts.generated_graph_sha256.asText() == target.artifacts.test_data_sha256.asText()
        json.readTree(data.toFile()).root.asText() == 'object_1'
        !Files.exists(dir.resolve('metadata.json'))

        where:
        scenario         | fixture                                       | execute | preparation     | outcome
        'generate-only'  | 'src/test/resources/frontend/cpp_nullptr.cpp' | false   | 'NOT_ATTEMPTED' | null
        'AST rejection'  | 'src/test/resources/executable/multiline.c'   | true    | 'NOT_PREPARED'  | 'UNSUPPORTED'
    }

    @Requires({ System.getProperty('heapmapper.joern.cli') != null && Files.isExecutable(Path.of('/usr/bin/clang')) })
    def 'the full control bundle is on disk at compiler entry and survives real #failure failure'() {
        given:
        def src = Path.of('src/test/resources/executable', fixture)
        def out = temp.resolve('observations')
        def before = temp.resolve('before-build')
        def wrapper = temp.resolve('clang')
        Files.writeString(wrapper, '''#!/bin/sh
set -eu
for arg do
    case "$arg" in */harness.cpp) cp -R "$CONTROL_TARGET" "$BEFORE_BUILD" ;; esac
done
exec /usr/bin/clang "$@"
''')
        assert wrapper.toFile().setExecutable(true)

        when:
        def result = cli(['analyze-source', src, '--joern-cli', System.getProperty('heapmapper.joern.cli'),
                          '--output-dir', out, '--execute'], [PATH: "$temp:${System.getenv('PATH')}",
                          CONTROL_TARGET: out.resolve('targets/target-001').toString(), BEFORE_BUILD: before.toString()])
        def report = json.readTree(out.resolve('report.json').toFile())
        def target = report.targets[0]

        then:
        result.code == 0
        report.targets.size() == 1
        target.preparation.status.asText() == 'GENERATED'
        target.artifacts.harness_preparation.asText() == 'PREPARED'
        target.execution.stage_outcome.asText() == 'COMPILE_ERROR'
        target.execution.stage_exit_code.asInt() != 0
        target.execution.compilation.asText() == 'FAILED'
        target.execution.compiler_diagnostic.asText().contains(diagnostic)
        target.execution.run.asText() == 'NOT_ATTEMPTED'
        target.artifacts.source_snapshot.asText() == 'SAVED'
        target.artifacts.harness.asText() == 'SAVED'
        target.artifacts.status.asText() == 'SAVED'
        def dir = out.resolve(target.artifacts.directory.asText())
        SourceDigest.sha256(dir.resolve('test-data.json')) == target.artifacts.generated_graph_sha256.asText()
        Files.mismatch(src, dir.resolve('source.cpp')) == -1L
        target.artifacts.instrumented_source.asText() == 'SAVED'
        target.artifacts.instrumented_source_sha256.asText() == SourceDigest.sha256(dir.resolve('instrumented.cpp'))
        def initial = checkedBundle(before, 'cpp')
        def finalState = checkedBundle(dir, 'cpp')
        initial.compilation_status == 'NOT_ATTEMPTED'
        initial.execution_status == 'NOT_ATTEMPTED'
        finalState.compilation_status == 'FAILED'
        finalState.execution_status == 'NOT_ATTEMPTED'
        finalState.stage_outcome == 'COMPILE_ERROR'
        initial.every { key, value -> key == 'compilation_status' || finalState[key] == value }

        when:
        def replay = cli(['replay', dir, '--output-dir', temp.resolve('replay')])

        then:
        replay.code == 1
        replay.result.outcome.asText() == 'COMPILE_ERROR'
        replay.result.compilation_diagnostic.asText().contains(diagnostic)
        replay.result.execution_status.asText() == 'NOT_ATTEMPTED'

        where:
        failure    | fixture                     | diagnostic
        'linker'   | 'control_link_error.cpp'    | 'report_control_value'
        'compiler' | 'control_compile_error.cpp' | "redefinition of 'main'"
    }

    @Requires({ System.getProperty('heapmapper.joern.cli') != null })
    def 'direct single deallocation exports the generated linked pair without executing'() {
        given:
        def src = Path.of('src/test/resources/executable/free_linked.c')
        def out = temp.resolve('observations')

        when:
        def result = cli(['analyze-source', src, '--joern-cli', System.getProperty('heapmapper.joern.cli'),
                          '--output-dir', out])
        def target = result.result.targets.find { it.kind.asText() == 'FREE' }

        then:
        result.code == 0
        target.preparation.status.asText() == 'GENERATED'
        target.artifacts.generated_graph_sha256.asText() ==~ /[0-9a-f]{64}/
        target.execution.isNull()
        target.artifacts.test_data.asText() == 'SAVED'
        def file = out.resolve(target.artifacts.directory.asText()).resolve('test-data.json')
        SourceDigest.sha256(file) == target.artifacts.generated_graph_sha256.asText()
        def graph = json.readTree(file.toFile())
        graph.objects.size() == 2
        graph.root.asText() == graph.objects[0].id.asText()
        graph.objects[0].pointers.next.asText() == graph.objects[1].id.asText()
        graph.objects[1].pointers.next.isNull()

        when: 'validate the initial graph for the free target without any harness or replay'
        def validation = cli(['validate-graph', file, '--output-dir', temp.resolve('validation')])

        then:
        validation.code == 0
        validation.result.status.asText() == 'VALID'
        validation.result.facts.objects.asInt() == 2
        validation.result.task.status.asText() == 'NOT_EVALUATED'
    }

    @Requires({ System.getProperty('heapmapper.joern.cli') != null && Files.isExecutable(Path.of('/usr/bin/clang')) })
    def 'published free control survives runtime outcome #expected'() {
        given: 'a process-level condition independent of the selected safe free'
        def src = temp.resolve('free_linked.c')
        Files.writeString(src, Files.readString(Path.of('src/test/resources/executable/free_linked.c')) +
                "\n#include <unistd.h>\n__attribute__((constructor)) static void setup(void) { $condition }\n")
        def out = temp.resolve('observations')

        when:
        def result = cli(['analyze-source', src, '--joern-cli', System.getProperty('heapmapper.joern.cli'),
                          '--output-dir', out, '--execute'])
        def target = result.result.targets.find { it.kind.asText() == 'FREE' }
        def metadata = checkedBundle(out.resolve(target.artifacts.directory.asText()), 'c')

        then:
        result.code == 0
        target.execution.stage_outcome.asText() == expected
        target.artifacts.status.asText() == 'SAVED'
        metadata.compilation_status == 'SUCCEEDED'
        metadata.stage_outcome == expected
        metadata.execution_status == (expected == 'TIMEOUT' ? 'UNKNOWN' : 'COMPLETED')
        metadata.stage_exit_code == exitCode || expected == 'UNRELATED_ASAN_ERROR' && metadata.stage_exit_code != 0

        when:
        def replay = cli(['replay', out.resolve(target.artifacts.directory.asText()), '--output-dir',
                          temp.resolve('replay'), '--run-timeout-ms', expected == 'TIMEOUT' ? '500' : '10000'])

        then:
        replay.code == 1
        replay.result.outcome.asText() == ['TIMEOUT':'EXECUTION_TIMEOUT', 'NO_EXPECTED_DIAGNOSTIC':'NONZERO_EXIT',
                                            'TARGET_NOT_REACHED':'TARGET_NOT_REACHED', 'UNRELATED_ASAN_ERROR':'ASAN_REPORTED'][expected]
        !replay.result.target_reached.asBoolean()

        where:
        condition                                                 | expected                 | exitCode
        '_Exit(9);'                                               | 'NO_EXPECTED_DIAGNOSTIC' | 9
        '_Exit(0);'                                               | 'TARGET_NOT_REACHED'     | 0
        'sleep(60);'                                              | 'TIMEOUT'                | null
        'volatile size_t n = (size_t)-1; free(malloc(n));'         | 'UNRELATED_ASAN_ERROR'   | null
    }

    private Map checkedBundle(Path dir, String ext) {
        Map metadata = json.readValue(dir.resolve('metadata.json').toFile(), Map)
        def payload = ["source.$ext", "instrumented.$ext", "harness.$ext", 'test-data.json']*.toString() as Set
        assert Files.list(dir).withCloseable { it.map { it.fileName.toString() }.toList().toSet() } == payload + 'metadata.json'
        assert metadata.sha256.keySet() == payload
        assert metadata.sha256.every { name, hash -> SourceDigest.sha256(dir.resolve(name)) == hash }
        assert metadata.generation_status == 'GENERATED'
        assert metadata.graph_export_status == 'SAVED'
        assert metadata.harness_preparation_status == 'PREPARED'
        assert metadata.artifact_export_status == 'SAVED'
        metadata
    }

    private static Map directoryHashes(Path dir) {
        Files.list(dir).withCloseable { it.toList().collectEntries { p -> [(p.fileName.toString()): SourceDigest.sha256(p)] } }
    }

    private Map cli(List args, Map environment = [:]) {
        def stdout = Files.createTempFile(temp, 'stdout-', '.json')
        def stderr = Files.createTempFile(temp, 'stderr-', '.txt')
        def command = [Path.of(System.getProperty('java.home'), 'bin/java'),
                       '-Djdk.lang.Process.launchMechanism=VFORK', "-Djava.io.tmpdir=$temp", '-cp',
                       System.getProperty('surefire.test.class.path', System.getProperty('java.class.path')),
                       'heapmapper.Main'] + args
        def builder = new ProcessBuilder(command.collect { it.toString() })
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        environment.each { k, v -> builder.environment().put(k, v.toString()) }
        def process = builder.start()
        try {
            assert process.waitFor(5, TimeUnit.MINUTES)
            assert Files.size(stderr) == 0 : Files.readString(stderr)
            return [code: process.exitValue(), result: json.readTree(stdout.toFile())]
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }
    }
}
