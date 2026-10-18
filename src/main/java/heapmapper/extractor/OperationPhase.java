package heapmapper.extractor;

/**
 * Distinguishes pre-call heap requirements from operations executed by the
 * target. A runtime operation must not be assumed to be materialized by the
 * input harness.
 */
public enum OperationPhase {
    /** A requirement on heap state before the target is called. */
    INITIAL_STATE_CONSTRAINT,

    /** An operation executed by the target while following the selected path. */
    RUNTIME_PATH_OPERATION,

    /** The operation at the user-selected target point. */
    TARGET_OPERATION
}
