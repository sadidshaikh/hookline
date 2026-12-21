package dev.hookline.common.messages;

/** What happened on one try. Mapping from HTTP results is in docs/04-low-level-design.md §4.6. */
public enum AttemptOutcome {
    SUCCEEDED,
    GONE,
    RATE_LIMITED,
    CLIENT_ERROR,
    SERVER_ERROR,
    TIMEOUT,
    NETWORK_ERROR,
    BLOCKED,
    SKIPPED_CIRCUIT_OPEN,
    ENDPOINT_DISABLED,
    ENDPOINT_DELETED,
    INTERNAL_ERROR
}
