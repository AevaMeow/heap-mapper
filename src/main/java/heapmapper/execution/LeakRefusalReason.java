package heapmapper.execution;

/** Typed reason why a requested leak check is not applicable to one target. */
public enum LeakRefusalReason {
    FUNCTION_OWNED_UNSUPPORTED,
    PATH_RELEASES_INPUT,
    CPP_TARGET,
    EXECUTION_UNSUPPORTED
}
