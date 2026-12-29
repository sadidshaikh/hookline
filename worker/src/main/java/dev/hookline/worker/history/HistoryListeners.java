package dev.hookline.worker.history;

import dev.hookline.common.messages.AttemptMessage;
import dev.hookline.common.messages.AttemptOutcome;
import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.DeliveryStatus;
import dev.hookline.common.messages.EventMessage;
import dev.hookline.common.messages.MalformedMessageException;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.topics.Topics;
import dev.hookline.worker.kafka.PoisonPublisher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The only writer of history tables (ADR-004). One batch listener per topic (events, deliveries, attempts), consumer group {@code history}.
 *
 * <p>Per batch: parse (unreadable records → poison) → collapse to one change per id → one batch upsert in one
 * database transaction → return, after which the container commits the Kafka offsets. If the database fails, the
 * method throws, nothing is committed, and the batch is retried until it succeeds (docs/04-low-level-design.md §5).
 * If the process dies between the database commit and the offset commit, the batch is written again; the upserts
 * make that harmless.
 */
@Component
public class HistoryListeners {

    private final MessageCodec codec;
    private final HistoryRepository history;
    private final TransactionTemplate tx;
    private final PoisonPublisher poison;
    private final HistoryLag lag;

    public HistoryListeners(MessageCodec codec, HistoryRepository history, TransactionTemplate tx,
                            PoisonPublisher poison, HistoryLag lag) {
        this.codec = codec;
        this.history = history;
        this.tx = tx;
        this.poison = poison;
        this.lag = lag;
    }

    @KafkaListener(id = "history-events", topics = Topics.EVENTS, groupId = "history",
            containerFactory = "historyContainerFactory")
    public void onEvents(List<ConsumerRecord<String, byte[]>> records) {
        lag.track(records, () -> writeEvents(records));
    }

    private void writeEvents(List<ConsumerRecord<String, byte[]>> records) {
        List<EventRow> rows = parse(records, EventMessage.class, e -> new EventRow(e.eventId(), e.tenantId(),
                e.appId(), e.eventType(), e.payload().toString(), e.idempotencyKey(), e.createdAt()));
        List<EventRow> collapsed = BatchCollapser.events(rows);
        if (!collapsed.isEmpty()) {
            tx.executeWithoutResult(status -> history.insertEvents(collapsed));
        }
    }

    /**
     * A message on {@code hookline.deliveries} means "this delivery is due": a new one from fan-out, or a replay.
     * Its row is {@code pending} with no attempts yet in its replay cycle. The precedence rule stops it from
     * overwriting a result from {@code attempts} that was written first.
     */
    @KafkaListener(id = "history-deliveries", topics = Topics.DELIVERIES, groupId = "history",
            containerFactory = "historyContainerFactory")
    public void onDeliveries(List<ConsumerRecord<String, byte[]>> records) {
        lag.track(records, () -> writeDeliveries(records));
    }

    private void writeDeliveries(List<ConsumerRecord<String, byte[]>> records) {
        Instant now = Instant.now();
        List<DeliveryRow> rows = parse(records, DeliveryMessage.class, d -> new DeliveryRow(d.deliveryId(),
                d.tenantId(), d.appId(), d.eventId(), d.endpointId(), "pending", d.replayNo(), d.attemptNo() - 1,
                null, null, null, null, d.eventCreatedAt(), now));
        List<DeliveryRow> collapsed = BatchCollapser.deliveries(rows);
        if (!collapsed.isEmpty()) {
            tx.executeWithoutResult(status -> history.upsertDeliveries(collapsed));
        }
    }

    /**
     * One attempt message writes four things in one database transaction: the attempt row, the hourly stats of its
     * endpoint (only if the attempt row was new), the delivery row's new state (only if it outranks what is there),
     * and, for {@code GONE}, the endpoint's auto-disable.
     */
    @KafkaListener(id = "history-attempts", topics = Topics.ATTEMPTS, groupId = "history",
            containerFactory = "historyContainerFactory")
    public void onAttempts(List<ConsumerRecord<String, byte[]>> records) {
        lag.track(records, () -> writeAttempts(records));
    }

    private void writeAttempts(List<ConsumerRecord<String, byte[]>> records) {
        List<AttemptMessage> attempts = parse(records, AttemptMessage.class, a -> a);
        if (attempts.isEmpty()) {
            return;
        }
        List<AttemptRow> attemptRows = new ArrayList<>(attempts.size());
        List<DeliveryRow> deliveryRows = new ArrayList<>(attempts.size());
        Set<UUID> gone = new LinkedHashSet<>();
        for (AttemptMessage a : attempts) {
            attemptRows.add(new AttemptRow(a.attemptId(), a.tenantId(), a.deliveryId(), a.endpointId(), a.replayNo(),
                    a.attemptNo(), a.outcome().name(), a.statusCode(), a.latencyMs(), a.error(), a.responseSnippet(),
                    a.startedAt(), StatsClass.of(a.outcome()), a.deliveryStatus() == DeliveryStatus.DEAD));
            deliveryRows.add(new DeliveryRow(a.deliveryId(), a.tenantId(), a.appId(), a.eventId(), a.endpointId(),
                    a.deliveryStatus().name().toLowerCase(Locale.ROOT), a.replayNo(), a.attemptNo(), a.statusCode(),
                    a.error(), a.deadReason() == null ? null : a.deadReason().name().toLowerCase(Locale.ROOT),
                    a.nextAttemptAt(), a.eventCreatedAt(), a.startedAt()));
            if (a.outcome() == AttemptOutcome.GONE) {
                gone.add(a.endpointId());
            }
        }
        List<AttemptRow> uniqueAttempts = BatchCollapser.attempts(attemptRows);
        List<DeliveryRow> collapsed = BatchCollapser.deliveries(deliveryRows);
        tx.executeWithoutResult(status -> {
            history.insertAttemptsAndCount(uniqueAttempts);
            history.upsertDeliveries(collapsed);
            if (!gone.isEmpty()) {
                history.disableGoneEndpoints(new ArrayList<>(gone));
            }
        });
    }

    private <M, R> List<R> parse(List<ConsumerRecord<String, byte[]>> records, Class<M> type, Function<M, R> toRow) {
        List<R> rows = new ArrayList<>(records.size());
        for (ConsumerRecord<String, byte[]> record : records) {
            try {
                rows.add(toRow.apply(codec.fromBytes(record.value(), type)));
            } catch (MalformedMessageException e) {
                poison.publish(record, e);
            }
        }
        return rows;
    }
}
