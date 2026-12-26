package dev.hookline.worker.delivery;

import dev.hookline.common.messages.AttemptMessage;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.topics.Topics;
import dev.hookline.worker.delivery.Router.Outgoing;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

/**
 * Publishes the results of a try and waits until Kafka confirms them: the {@link AttemptMessage} and, if the
 * delivery isn't done, where it goes next (a retry tier, {@code deferred} or the DLQ). A record's offset is marked
 * done only after this returns, so neither is ever lost: if Kafka is down this keeps retrying (the partition's
 * commit waits and its window eventually pauses it); if the worker stops first, the record is read again.
 *
 * <p>The two sends are not atomic (no Kafka transaction: one per record would be far too slow). On a retry only
 * the messages not yet confirmed are sent again. A send that timed out but did reach Kafka is sent twice; a second
 * attempt row is absorbed by its primary key, a second routing message means the delivery runs twice with the same
 * {@code webhook-id}, which receivers drop (05 "Where duplicates can happen").
 */
@Component
public class ResultPublisher {

    private static final Logger log = LoggerFactory.getLogger(ResultPublisher.class);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(10);

    private final KafkaTemplate<String, byte[]> kafka;
    private final MessageCodec codec;

    public ResultPublisher(@Qualifier("plainTemplate") KafkaTemplate<String, byte[]> kafka, MessageCodec codec) {
        this.kafka = kafka;
        this.codec = codec;
    }

    /**
     * @param next where the delivery goes next, or null when it is done
     * @throws InterruptedException if the worker is shutting down; the record is then left for the next owner
     */
    public void publish(AttemptMessage attempt, Outgoing next) throws InterruptedException {
        List<ProducerRecord<String, byte[]>> pending = new ArrayList<>();
        pending.add(new ProducerRecord<>(Topics.ATTEMPTS, attempt.deliveryId().toString(), codec.toBytes(attempt)));
        if (next != null) {
            pending.add(toRecord(next));
        }
        sendAll(pending, attempt.deliveryId().toString());
    }

    /** Only a routing message: a deferral, where no try happened. */
    public void publish(Outgoing next) throws InterruptedException {
        List<ProducerRecord<String, byte[]>> pending = new ArrayList<>(List.of(toRecord(next)));
        sendAll(pending, next.message().deliveryId().toString());
    }

    /** Keyed by endpointId like every delivery message, so an endpoint's deliveries share a partition. */
    private ProducerRecord<String, byte[]> toRecord(Outgoing next) {
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(next.topic(),
                next.message().endpointId().toString(), codec.toBytes(next.message()));
        if (next.message().dueAt() != null) {
            DueTime.write(record.headers(), next.message().dueAt());
        }
        return record;
    }

    private void sendAll(List<ProducerRecord<String, byte[]>> pending, String deliveryId) throws InterruptedException {
        long backoffMs = 200;
        while (true) {
            List<CompletableFuture<SendResult<String, byte[]>>> sent = new ArrayList<>();
            for (ProducerRecord<String, byte[]> record : pending) {
                try {
                    sent.add(kafka.send(record));
                } catch (RuntimeException e) {
                    // send() itself throws when it can't get topic metadata in time (Kafka down).
                    sent.add(CompletableFuture.failedFuture(e));
                }
            }
            List<ProducerRecord<String, byte[]>> failed = new ArrayList<>();
            Exception lastError = null;
            for (int i = 0; i < pending.size(); i++) {
                try {
                    sent.get(i).get(10, TimeUnit.SECONDS);
                } catch (ExecutionException | TimeoutException e) {
                    failed.add(pending.get(i));
                    lastError = e;
                }
            }
            if (failed.isEmpty()) {
                return;
            }
            log.warn("Publishing results of delivery {} failed ({} of {} unconfirmed), retrying in {} ms: {}",
                    deliveryId, failed.size(), pending.size(), backoffMs, lastError.getMessage());
            pending = failed;
            Thread.sleep(backoffMs);
            backoffMs = Math.min(backoffMs * 2, MAX_BACKOFF.toMillis());
        }
    }
}
