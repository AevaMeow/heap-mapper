package heapmapper.model;

public enum ViolationKind {
    NULL_DEREFERENCE,
    USE_AFTER_FREE,
    DOUBLE_FREE,
    UNINITIALIZED_POINTER_USE
}
