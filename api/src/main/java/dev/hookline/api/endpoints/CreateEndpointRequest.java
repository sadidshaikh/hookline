package dev.hookline.api.endpoints;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * @param eventTypes      empty or missing means all event types
 * @param rateLimitPerSec defaults to 50
 */
public record CreateEndpointRequest(
        @NotBlank
        String url,

        @Size(max = EventTypes.MAX_COUNT)
        List<@NotNull @Size(max = EventTypes.MAX_LENGTH) @Pattern(regexp = EventTypes.PATTERN, message = EventTypes.MESSAGE) String> eventTypes,

        @Min(1) @Max(1000)
        Integer rateLimitPerSec) {

    static final int DEFAULT_RATE_LIMIT = 50;
}
