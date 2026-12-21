package dev.hookline.common.messages;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Delivery status, written in lower case as in the {@code deliveries.status} column. */
public enum DeliveryStatus {
    @JsonProperty("pending") PENDING,
    @JsonProperty("retrying") RETRYING,
    @JsonProperty("succeeded") SUCCEEDED,
    @JsonProperty("dead") DEAD
}
