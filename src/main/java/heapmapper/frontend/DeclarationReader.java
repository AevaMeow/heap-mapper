package heapmapper.frontend;

import heapmapper.cpg.DeclarationFacts;

import java.io.IOException;
import java.nio.file.Path;

/** Reads declaration facts of one source file with a second frontend. */
@FunctionalInterface
public interface DeclarationReader {

    DeclarationFacts read(Path source) throws IOException;
}
