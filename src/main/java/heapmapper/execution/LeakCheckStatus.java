package heapmapper.execution;

public enum LeakCheckStatus {
    NOT_REQUESTED,
    UNAVAILABLE,
    OWNERSHIP_UNSPECIFIED,
    NOT_APPLICABLE,
    NOT_REPORTED,
    REPORTED,
    OTHER_DIAGNOSTIC,
    INCOMPLETE,
    TECHNICAL_FAILURE
}
