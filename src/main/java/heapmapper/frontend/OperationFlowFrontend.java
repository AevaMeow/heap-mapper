package heapmapper.frontend;

import heapmapper.cpg.OperationFlowGraph;

import java.io.IOException;

/** External source-analysis boundary for method-wide operation flow. */
public interface OperationFlowFrontend {

    OperationFlowGraph inspect(OperationFlowRequest request) throws IOException;
}
