package heapmapper

import com.fasterxml.jackson.databind.ObjectMapper
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class ReplaySpec extends Specification {
    @TempDir Path temp
    def json = new ObjectMapper()

    def 'rejects #damage before compiler invocation and publishes an independent report'() {
        given:
        def dir = Files.createDirectory(temp.resolve('bundle'))
        def payload = ['test-data.json':'{}', 'source.c':'/* control */', 'instrumented.c':'/* copy */',
                       'harness.c':'#include "instrumented.c"\n']
        def hashes = payload.collectEntries { k,v -> [(k):SourceDigest.sha256(Files.writeString(dir.resolve(k), v))] }
        def m = [id:'target-001', language:'C', standard:'c11', sha256:hashes,
                 target:[function:'inspect',location:[file:'/removed/control.c',line:1]],
                 generation_status:'GENERATED',graph_export_status:'SAVED', harness_preparation_status:'PREPARED',
                 artifact_export_status:'SAVED',stage_outcome:'TARGET_REACHED']
        def metadata = dir.resolve('metadata.json')
        if (damage == 'wrong standard') m.standard = 'c++17'
        if (damage == 'wrong language') m.language = 'CXX17'
        if (damage == 'outside name') hashes['../harness.c'] = hashes.remove('harness.c')
        json.writeValue(metadata.toFile(), m)
        switch(damage) {
            case 'missing harness': Files.delete(dir.resolve('harness.c')); break
            case 'missing instrumented': Files.delete(dir.resolve('instrumented.c')); break
            case 'modified source': Files.writeString(dir.resolve('source.c'), 'changed'); break
            case 'modified graph': Files.writeString(dir.resolve('test-data.json'), '{"changed":true}'); break
            case 'invalid metadata': Files.writeString(metadata, '{'); break
            case 'source symlink':
                def moved = Files.move(dir.resolve('source.c'), temp.resolve('outside.c'))
                Files.createSymbolicLink(dir.resolve('source.c'), moved); break
        }
        def out = temp.resolve('replay')

        when:
        def code = Main.run(['replay', dir.toString(), '--compiler', '/absent', '--output-dir', out.toString()] as String[])
        def report = json.readValue(out.resolve('replay-report.json').toFile(), Map)

        then:
        code == 1
        report.failed_stage == stage
        report.outcome == (stage == 'integrity' ? 'INTEGRITY_MISMATCH' : 'PACKAGE_ERROR')
        report.reason
        report.compiler_version_status == 'NOT_ATTEMPTED'
        report.compilation_status == 'NOT_ATTEMPTED'
        report.execution_status == 'NOT_ATTEMPTED'
        report.target_reached == null
        Files.size(out.resolve('compiler.stdout.log')) == 0
        Files.size(out.resolve('execution.stderr.log')) == 0

        where:
        damage                 | stage
        'missing harness'      | 'load'
        'modified source'      | 'integrity'
        'modified graph'       | 'integrity'
        'invalid metadata'     | 'load'
        'missing instrumented' | 'load'
        'source symlink'       | 'load'
        'wrong standard'       | 'load'
        'wrong language'       | 'load'
        'outside name'         | 'load'
    }

    def 'output reservation preserves an earlier result and rejects overlap including symlink aliases'() {
        given:
        def dir = Files.createDirectory(temp.resolve('bundle'))
        def alias = Files.createSymbolicLink(temp.resolve('alias'), dir)
        def out = temp.resolve('replay')
        def run = { Path p -> Main.run(['replay',dir.toString(),'--output-dir',p.toString()] as String[]) }

        expect:
        run(out) == 1 // missing manifest still produces a report
        def old = SourceDigest.sha256(out.resolve('replay-report.json'))
        run(out) == 1
        SourceDigest.sha256(out.resolve('replay-report.json')) == old
        run(dir.resolve('parent/replay')) == 1
        run(alias.resolve('parent/replay')) == 1
        Files.list(dir).withCloseable { it.count() } == 0
    }
}
