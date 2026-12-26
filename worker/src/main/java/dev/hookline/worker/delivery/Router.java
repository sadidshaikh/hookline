package dev.hookline.worker.delivery;

import dev.hookline.common.messages.DeadReason;
import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.DeliveryStatus;
import dev.hookline.common.topics.Topics;
import dev.hookline.worker.delivery.Classification.Routing;
import java.time.Instant;

/**
 * ★ Decides where a delivery goes after a try: done, a retry tier, or dead in the DLQ
 * (docs/04-low-level-design.md §4.1, §4.6). A pure function of (delivery, verdict, now), so every path is easy to
 * test and to reason about.
 *
 * <pre>
 * verdict          next                                      delivery status
 * Done             nothing                                   succeeded
 * Dead(reason)     hookline.dlq                              dead (reason)
 * NextTier         hookline.retry.(tier+1); dlq after tier 5 retrying / dead (exhausted)
 * RetryAfter(w)    hookline.retry.(max(tier+1, smallest tier ≥ w)); dlq after tier 5
 * </pre>
 *
 * <p><b>The tier only ever goes up.</b> A 429 picks the smallest tier whose delay covers {@code Retry-After}, but
 * never one below {@code tier + 1}. Otherwise a receiver answering "429, retry after 1 s" forever would keep a
 * delivery on tier 1 forever; this way every delivery ends within the six tries of FR-9.
 *
 * <p>The next message keeps {@code deliveryId} (so {@code webhook-id} stays the same for the receiver) and
 * {@code replayNo}, and gets {@code attemptNo + 1}.
 *
 * <p>Deferral (§4.6 Q3) is not a verdict on a try: nothing was sent. {@link #defer} re-queues the delivery
 * unchanged on {@code hookline.deferred}.
 */
public final class Router {

    /** Where the delivery goes next. {@code next} is null when it is done. */
    public record Route(DeliveryStatus status, DeadReason deadReason, Instant nextAttemptAt, Outgoing next) {
    }

    /** A message to publish. */
    public record Outgoing(String topic, DeliveryMessage message) {
    }

    private final RetrySchedule schedule;

    public Router(RetrySchedule schedule) {
        this.schedule = schedule;
    }

    public Route route(DeliveryMessage delivery, Routing verdict, Instant now) {
        return switch (verdict) {
            case Routing.Done done -> new Route(DeliveryStatus.SUCCEEDED, null, null, null);
            case Routing.Dead dead -> dead(delivery, dead.reason());
            case Routing.NextTier next -> retry(delivery, delivery.tier() + 1, now);
            case Routing.RetryAfter later -> retry(delivery,
                    Math.max(delivery.tier() + 1, schedule.smallestTierCovering(later.retryAfter())), now);
        };
    }

    /** Same tier, same attempt number: the try didn't happen. Due again after the deferred delay. */
    public Outgoing defer(DeliveryMessage d, Instant now) {
        long dueAt = schedule.deferredDueAt(now).toEpochMilli();
        return new Outgoing(Topics.DEFERRED, new DeliveryMessage(d.v(), d.deliveryId(), d.eventId(), d.tenantId(),
                d.appId(), d.endpointId(), d.eventType(), d.payload(), d.eventCreatedAt(), d.replayNo(),
                d.attemptNo(), d.tier(), dueAt, null));
    }

    private Route retry(DeliveryMessage d, int tier, Instant now) {
        if (tier > Topics.LAST_TIER) {
            return dead(d, DeadReason.EXHAUSTED);
        }
        Instant dueAt = schedule.dueAt(tier, now);
        DeliveryMessage next = new DeliveryMessage(d.v(), d.deliveryId(), d.eventId(), d.tenantId(), d.appId(),
                d.endpointId(), d.eventType(), d.payload(), d.eventCreatedAt(), d.replayNo(),
                d.attemptNo() + 1, tier, dueAt.toEpochMilli(), null);
        return new Route(DeliveryStatus.RETRYING, null, dueAt, new Outgoing(Topics.retry(tier), next));
    }

    /** The DLQ copy keeps the last try's numbers and says why it died. Replay reads Postgres, not the DLQ. */
    private static Route dead(DeliveryMessage d, DeadReason reason) {
        DeliveryMessage dead = new DeliveryMessage(d.v(), d.deliveryId(), d.eventId(), d.tenantId(), d.appId(),
                d.endpointId(), d.eventType(), d.payload(), d.eventCreatedAt(), d.replayNo(), d.attemptNo(),
                d.tier(), null, reason);
        return new Route(DeliveryStatus.DEAD, reason, null, new Outgoing(Topics.DLQ, dead));
    }
}
