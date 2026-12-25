package heapmapper.pipeline;

import heapmapper.cpg.DeclarationFacts;

import java.io.IOException;
import java.nio.file.Path;

/** Supplies the declaration facts of a source file to the batch orchestrator. */
@FunctionalInterface
public interface DeclarationFactsSource {

    DeclarationFacts declarationFacts(Path source) throws IOException;
}
