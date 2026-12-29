package dev.hookline.worker.history;

import dev.hookline.common.messages.AttemptOutcome;

/**
 * Which counter of {@code endpoint_stats_hourly} an attempt adds to (docs/08-dashboard.md §3.3). The switch has no
 * default, so a new {@link AttemptOutcome} doesn't compile until it is classified here.
 */
public enum StatsClass {
    /** The receiver accepted the delivery. */
    SUCCEEDED,
    /** A call was made (or refused by the SSRF guard) and did not succeed: counts against the success rate. */
    FAILED,
    /** No call was made: circuit open, endpoint disabled or deleted. Shown apart and left out of the rate. */
    SKIPPED;

    public static StatsClass of(AttemptOutcome outcome) {
        return switch (outcome) {
            case SUCCEEDED -> SUCCEEDED;
            case GONE, RATE_LIMITED, CLIENT_ERROR, SERVER_ERROR, TIMEOUT, NETWORK_ERROR, BLOCKED, INTERNAL_ERROR ->
                    FAILED;
            case SKIPPED_CIRCUIT_OPEN, ENDPOINT_DISABLED, ENDPOINT_DELETED -> SKIPPED;
        };
    }
}
