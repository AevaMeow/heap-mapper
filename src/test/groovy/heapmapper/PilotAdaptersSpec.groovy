package heapmapper

import com.fasterxml.jackson.databind.ObjectMapper
import org.opentest4j.TestAbortedException
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class PilotAdaptersSpec extends Specification {
    @TempDir Path temp
    def json = new ObjectMapper()

    private static final Path PYTHON3 = System.getenv('PATH')?.split(File.pathSeparator)
        ?.collect { Path.of(it, 'python3') }?.find { Files.isExecutable(it) }

    def setup() {
        if (PYTHON3 == null) throw new TestAbortedException('python3 is not on PATH: adapter tests are skipped')
    }

    private void run(List command) {
        def log = temp.resolve('cli.log').toFile()
        def child = new ProcessBuilder(command.collect { it.toString() }).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assert child.waitFor(40, TimeUnit.SECONDS)
            assert child.exitValue() == 0 : log.text
        } finally { if (child.alive) child.destroyForcibly() }
    }

    def 'bounded interpreter and decoder regression cases'() {
        when:
        run(['python3', '-B', 'tools/pilot_adapters/test_adapters.py'])
        then:
        noExceptionThrown()
    }

    def 'actual #tool artifact projects only evidenced input and calls independent validator'() {
        given:
        def out = temp.resolve('observations')
        def cmd = ['python3','-B','tools/pilot_adapters/adapt.py',tool,'src/test/resources/pilot-adapters/'+fixture,
                   '--abi','x86_64-linux-lp64-le','--control',control,'--source',source,'--output-dir',out,
                   '--requirements','docs/experiment-adapters/bounded-pilot.json','--classpath',
                   System.getProperty('surefire.test.class.path', System.getProperty('java.class.path'))]
        if (tool == 'klee') cmd += ['--driver','docs/experiment-adapters/klee/topology.c']
        when:
        run(cmd)
        def entries = json.readValue(out.resolve('inventory.json').toFile(), List)
        def graphs = entries.findAll { it.reconstruction == 'RECOVERED' }
        then:
        entries.size() == count
        graphs.size() == 1
        graphs[0].task == 'VALID'
        graphs[0].representation == 'VALID'
        entries.every { it.correspondence == 'NOT_EVALUATED' && it.execution == 'NOT_EVALUATED' }
        entries.findAll { it.reconstruction != 'RECOVERED' }.every { it.reconstruction == 'NOT_EVALUATED' && it.task == 'NOT_EVALUATED' }
        where:
        tool    | fixture                        | control               | source                                | count
        'utbot' | 'guarded_cell_dot_c_test.cpp'  | 'guarded_cell'        | 'examples/source/guarded_cell.c'       | 3
        'klee'  | 'ktests'                       | 'inspect_doubly_list' | 'examples/targets/inspect_doubly_list.c' | 1
    }
}
