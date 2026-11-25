package heapmapper.frontend;

import heapmapper.cpg.OperationCandidateCatalog;

import java.io.IOException;

/** External source-analysis boundary for selectable target discovery. */
public interface OperationCatalogFrontend {

    OperationCandidateCatalog discover(OperationCatalogRequest request) throws IOException;
}
