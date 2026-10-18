package heapmapper.frontend;

import java.io.IOException;

/**
 * External source-analysis boundary. Implementations may use Joern or another
 * frontend, but the rest of heap-mapper only consumes the neutral CPG model.
 */
public interface SourceFrontend {

    SourceAnalysisResult analyze(SourceAnalysisRequest request) throws IOException;
}
