package dev.hookline.api.ingest;

import dev.hookline.api.auth.Tenant;
import dev.hookline.api.web.NotFoundException;
import dev.hookline.common.ids.Ids;
import dev.hookline.common.messages.EventMessage;
import dev.hookline.common.messages.Messages;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/** Accepting one event: resolve the app, run idempotency, publish (docs/04-low-level-design.md §2). */
@Service
public class IngestService {

    /** @param duplicate true when an earlier request with the same key already stored this event (200, not 202) */
    public record Result(UUID eventId, boolean duplicate) {
    }

    private final AppCache apps;
    private final IdempotencyService idempotency;
    private final EventPublisher publisher;

    public IngestService(AppCache apps, IdempotencyService idempotency, EventPublisher publisher) {
        this.apps = apps;
        this.idempotency = idempotency;
        this.publisher = publisher;
    }

    public Result ingest(Tenant tenant, String appUid, IngestRequest request) {
        UUID appId = apps.appId(tenant.id(), appUid)
                .orElseThrow(() -> new NotFoundException("Application '" + appUid + "'"));

        if (request.idempotencyKey() == null) {
            UUID eventId = Ids.newV7();
            MDC.put("eventId", eventId.toString()); // on every log line of this request; MdcCleanupFilter clears it
            publisher.publish(message(eventId, tenant.id(), appId, request));
            return new Result(eventId, false);
        }

        // Derived from the key: a repeat that gets past Redis still produces the same eventId.
        UUID eventId = Ids.eventIdForKey(tenant.id(), appId, request.idempotencyKey());
        MDC.put("eventId", eventId.toString());
        IdempotencyService.Begin begin =
                idempotency.begin(tenant.id(), appId, request.idempotencyKey(), eventId, request.bodyHash());

        return switch (begin) {
            case IdempotencyService.Begin.Claimed(IdempotencyService.Claim claim) -> {
                try {
                    publisher.publish(message(eventId, tenant.id(), appId, request));
                } catch (IngestExceptions.PublishFailed e) {
                    idempotency.release(claim);
                    throw e;
                }
                idempotency.complete(claim);
                yield new Result(eventId, false);
            }
            case IdempotencyService.Begin.AlreadyDone(UUID previous, boolean sameBody) -> {
                if (!sameBody) {
                    throw new IngestExceptions.IdempotencyMismatch();
                }
                yield new Result(previous, true);
            }
            case IdempotencyService.Begin.InProgress() -> throw new IngestExceptions.IdempotencyInProgress();
            case IdempotencyService.Begin.Unavailable() -> {
                publisher.publish(message(eventId, tenant.id(), appId, request));
                yield new Result(eventId, false);
            }
        };
    }

    private static EventMessage message(UUID eventId, UUID tenantId, UUID appId, IngestRequest request) {
        return new EventMessage(Messages.VERSION, eventId, tenantId, appId, request.eventType(), request.payload(),
                request.idempotencyKey(), Instant.now());
    }
}
