package dev.hookline.common.messages;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Why a delivery is dead, written in lower case as in the {@code deliveries.dead_reason} column. */
public enum DeadReason {
    @JsonProperty("exhausted") EXHAUSTED,
    @JsonProperty("gone") GONE,
    @JsonProperty("endpoint_disabled") ENDPOINT_DISABLED,
    @JsonProperty("endpoint_deleted") ENDPOINT_DELETED,
    @JsonProperty("ssrf_blocked") SSRF_BLOCKED
}
