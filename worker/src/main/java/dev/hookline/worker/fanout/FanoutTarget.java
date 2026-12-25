package dev.hookline.worker.fanout;

import java.util.Set;
import java.util.UUID;

/**
 * What fan-out needs to know about an active endpoint.
 *
 * @param eventTypes empty = every event type
 */
public record FanoutTarget(UUID endpointId, Set<String> eventTypes) {

    public boolean accepts(String eventType) {
        return eventTypes.isEmpty() || eventTypes.contains(eventType);
    }
}
