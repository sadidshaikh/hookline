package dev.hookline.worker.history;

import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.EventMessage;
import dev.hookline.common.messages.MalformedMessageException;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.topics.Topics;
import dev.hookline.worker.kafka.PoisonPublisher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The only writer of history tables (ADR-004). One batch listener per topic, consumer group {@code history}.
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

    public HistoryListeners(MessageCodec codec, HistoryRepository history, TransactionTemplate tx,
                            PoisonPublisher poison) {
        this.codec = codec;
        this.history = history;
        this.tx = tx;
        this.poison = poison;
    }

    @KafkaListener(id = "history-events", topics = Topics.EVENTS, groupId = "history",
            containerFactory = "historyContainerFactory")
    public void onEvents(List<ConsumerRecord<String, byte[]>> records) {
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
        Instant now = Instant.now();
        List<DeliveryRow> rows = parse(records, DeliveryMessage.class, d -> new DeliveryRow(d.deliveryId(),
                d.tenantId(), d.appId(), d.eventId(), d.endpointId(), "pending", d.replayNo(), d.attemptNo() - 1,
                null, null, null, null, d.eventCreatedAt(), now));
        List<DeliveryRow> collapsed = BatchCollapser.deliveries(rows);
        if (!collapsed.isEmpty()) {
            tx.executeWithoutResult(status -> history.upsertDeliveries(collapsed));
        }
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
