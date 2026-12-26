package dev.hookline.worker.delivery;

import dev.hookline.common.messages.AttemptOutcome;
import dev.hookline.common.messages.DeadReason;
import java.time.Duration;

/**
 * The verdict on one try: what happened, what it means for the endpoint's circuit, and where the delivery goes next
 * (one row of the table in docs/04-low-level-design.md §4.6).
 */
public record Classification(AttemptOutcome outcome, CircuitSignal circuit, Routing routing) {

    /** How the try counts for the circuit breaker; {@code NONE} = no call was made. */
    public enum CircuitSignal { SUCCESS, FAILURE, NEUTRAL, NONE }

    /** Where the delivery goes next. The {@link Router} turns this into a Kafka message. */
    public sealed interface Routing {
        /** Delivered; nothing more to do. */
        record Done() implements Routing {}

        /** Stop trying; the delivery is dead for this reason. */
        record Dead(DeadReason reason) implements Routing {}

        /** Try again from the next tier (dead with {@code exhausted} after tier 5). */
        record NextTier() implements Routing {}

        /** 429: wait at least {@code retryAfter} ({@code null} if the receiver sent none or it was unreadable). */
        record RetryAfter(Duration retryAfter) implements Routing {}
    }
}
