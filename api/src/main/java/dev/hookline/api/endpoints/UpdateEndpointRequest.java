package dev.hookline.api.endpoints;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/** PATCH body: every field is optional; a missing (or null) field is left unchanged. */
public record UpdateEndpointRequest(
        @Size(min = 1, max = 2048)
        String url,

        @Size(max = EventTypes.MAX_COUNT)
        List<@NotNull @Size(max = EventTypes.MAX_LENGTH) @Pattern(regexp = EventTypes.PATTERN, message = EventTypes.MESSAGE) String> eventTypes,

        @Min(1) @Max(1000)
        Integer rateLimitPerSec,

        @Pattern(regexp = "active|disabled", message = "must be active or disabled")
        String status) {

    @AssertTrue(message = "send at least one of url, eventTypes, rateLimitPerSec, status")
    boolean isNotEmpty() {
        return url != null || eventTypes != null || rateLimitPerSec != null || status != null;
    }
}
