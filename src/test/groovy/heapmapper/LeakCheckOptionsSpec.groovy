package heapmapper

import com.fasterxml.jackson.databind.ObjectMapper
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class LeakCheckOptionsSpec extends Specification {

    @TempDir
    Path temp

    def "analyze-source rejects #description before any work"() {
        when:
        def run = cli(args)

        then:
        run.code == 2
        run.stderr.contains(message)

        where:
        description                              | args                                               | message
        "--check-leaks without --execute"         | ['analyze-source', 'x.c', '--check-leaks']         | 'require --execute'
        "--input-ownership without --execute"     | ['analyze-source', 'x.c', '--input-ownership', 'HARNESS_OWNED'] | 'require --execute'
        "an unknown ownership"                    | ['analyze-source', 'x.c', '--execute', '--input-ownership', 'CALLED'] | "unsupported --input-ownership 'CALLED'"
        "a repeated ownership"                    | ['analyze-source', 'x.c', '--execute', '--input-ownership', 'UNSPECIFIED', '--input-ownership', 'HARNESS_OWNED'] | 'duplicate --input-ownership'
        "an ownership without a value"            | ['analyze-source', 'x.c', '--execute', '--input-ownership'] | 'missing value for --input-ownership'
    }

    def "the leak options are accepted with --execute and the notes name the contract: #description"() {
        given:
        def source = Files.writeString(temp.resolve('missing.c'), 'int x;')

        when:
        def run = cli(['analyze-source', source.toString(), '--execute', '--check-leaks'] + ownershipOption)

        then:
        run.code == 2
        !run.stderr.contains('require --execute')
        run.stderr.contains('--joern-cli')
        run.stderr.contains('--check-leaks without --input-ownership') == undefinedNote
        run.stderr.contains('HARNESS_OWNED is a contract given by the user for the whole call:'
                + ' the function does not release input objects; the model checks the path up to the target operation only') == contractNote

        where:
        description                            | ownershipOption                          | undefinedNote | contractNote
        "HARNESS_OWNED names the user contract" | ['--input-ownership', 'HARNESS_OWNED']    | false         | true
        "FUNCTION_OWNED"                        | ['--input-ownership', 'FUNCTION_OWNED']   | false         | false
        "UNSPECIFIED given explicitly"          | ['--input-ownership', 'UNSPECIFIED']      | false         | false
        "no ownership at all"                   | []                                       | true          | false
    }

    private Map cli(List args) {
        def stdout = Files.createTempFile(temp, 'stdout-', '.txt')
        def stderr = Files.createTempFile(temp, 'stderr-', '.txt')
        def command = [Path.of(System.getProperty('java.home'), 'bin/java'),
                       '-Djdk.lang.Process.launchMechanism=VFORK', "-Djava.io.tmpdir=$temp", '-cp',
                       System.getProperty('surefire.test.class.path', System.getProperty('java.class.path')),
                       'heapmapper.Main'] + args
        def builder = new ProcessBuilder(command.collect { it.toString() })
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        def process = builder.start()
        assert process.waitFor(2, TimeUnit.MINUTES)
        return [code: process.exitValue(), stderr: Files.readString(stderr), stdout: Files.readString(stdout)]
    }
}
