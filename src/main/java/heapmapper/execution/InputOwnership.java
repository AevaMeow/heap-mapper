package heapmapper.execution;

/** Who is responsible for releasing the input objects of one experimental run. */
public enum InputOwnership {
    UNSPECIFIED,
    HARNESS_OWNED,
    FUNCTION_OWNED
}
