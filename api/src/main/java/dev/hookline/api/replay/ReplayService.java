package dev.hookline.api.replay;

import dev.hookline.api.auth.Tenant;
import dev.hookline.api.replay.ReplayRepository.ReplayRow;
import dev.hookline.api.web.ConflictException;
import dev.hookline.api.web.Cursor;
import dev.hookline.api.web.NotFoundException;
import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.messages.Messages;
import dev.hookline.common.topics.Topics;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

/**
 * Replay (docs/04-low-level-design.md §6): publish a delivery again as a fresh first try on
 * {@code hookline.deliveries}, with {@code replayNo + 1}, {@code attemptNo = attempt_count + 1} and tier 0 (a full
 * retry budget). The history writer turns the row back to {@code pending}: a higher {@code replayNo} outranks
 * everything before it.
 *
 * <p>{@code webhook-id} stays the same: a dead delivery never reached the receiver, and replaying a success is an
 * intentional re-send.
 *
 * <p>Not guarded against double clicks: two replays of the same delivery before the history writer updates the row
 * both publish {@code replayNo + 1}. Both copies carry the same {@code webhook-id}, so the receiver drops the second,
 * and the rows collapse into one.
 */
@Service
public class ReplayService {

    public static final int MAX_BULK = 10_000;

    public record Replayed(UUID deliveryId, int replayNo) {
    }

    public record BulkReplayed(int replayed, String nextCursor) {
    }

    private final ReplayRepository repository;
    private final KafkaTemplate<String, byte[]> kafka;
    private final MessageCodec codec;

    public ReplayService(ReplayRepository repository, KafkaTemplate<String, byte[]> kafka, MessageCodec codec) {
        this.repository = repository;
        this.kafka = kafka;
        this.codec = codec;
    }

    public Replayed replayOne(Tenant tenant, UUID deliveryId) {
        ReplayRow row = repository.find(tenant.id(), deliveryId)
                .orElseThrow(() -> new NotFoundException("delivery"));
        if (!"succeeded".equals(row.status()) && !"dead".equals(row.status())) {
            throw new ConflictException("Delivery is " + row.status() + "; only succeeded or dead deliveries can "
                    + "be replayed");
        }
        if (row.payload() == null) {
            throw new ConflictException("The delivery's event is not recorded yet; try again shortly");
        }
        DeliveryMessage message = toMessage(row);
        waitForAll(List.of(send(message)));
        return new Replayed(deliveryId, message.replayNo());
    }

    /**
     * Up to {@link #MAX_BULK} dead deliveries per call. All are sent, then all are awaited; if any fails the call
     * fails (503) and the client repeats it. Repeating re-sends those that did go through, with the same
     * {@code replayNo} if the history writer hasn't caught up: duplicates with the same {@code webhook-id}.
     */
    public BulkReplayed replayEndpoint(Tenant tenant, UUID endpointId, Instant since, String cursor) {
        if (!repository.endpointExists(tenant.id(), endpointId)) {
            throw new NotFoundException("endpoint");
        }
        UUID after = cursor == null ? Cursor.START : Cursor.decode(cursor);
        List<ReplayRow> rows = repository.deadSince(tenant.id(), endpointId, since, after, MAX_BULK + 1);
        boolean more = rows.size() > MAX_BULK;
        List<ReplayRow> page = more ? rows.subList(0, MAX_BULK) : rows;
        List<CompletableFuture<?>> sent = new ArrayList<>(page.size());
        int replayed = 0;
        for (ReplayRow row : page) {
            if (row.payload() == null) {
                continue; // event row not written yet; a later call picks it up (it is still dead)
            }
            sent.add(send(toMessage(row)));
            replayed++;
        }
        waitForAll(sent);
        String next = more ? Cursor.encode(page.getLast().deliveryId()) : null;
        return new BulkReplayed(replayed, next);
    }

    private DeliveryMessage toMessage(ReplayRow row) {
        return new DeliveryMessage(Messages.VERSION, row.deliveryId(), row.eventId(), row.tenantId(), row.appId(),
                row.endpointId(), row.eventType(), codec.mapper().readTree(row.payload()), row.eventCreatedAt(),
                row.replayNo() + 1, row.attemptCount() + 1, 0, null, null);
    }

    /** Keyed by endpointId, like fan-out's messages, so an endpoint's deliveries share a partition. */
    private CompletableFuture<?> send(DeliveryMessage message) {
        try {
            return kafka.send(Topics.DELIVERIES, message.endpointId().toString(), codec.toBytes(message));
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e); // send() throws when Kafka metadata is unavailable
        }
    }

    private static void waitForAll(List<CompletableFuture<?>> sent) {
        try {
            CompletableFuture.allOf(sent.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ReplayFailed(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new ReplayFailed(e);
        }
    }

    /** Kafka didn't confirm every message: 503, and the client repeats the call. */
    public static class ReplayFailed extends RuntimeException {
        public ReplayFailed(Throwable cause) {
            super("The replay could not be queued completely. Retry.", cause);
        }
    }
}
