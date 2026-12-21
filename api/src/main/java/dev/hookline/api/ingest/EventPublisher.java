package dev.hookline.api.ingest;

import dev.hookline.common.messages.EventMessage;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.topics.Topics;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Writes an event to {@code hookline.events} and waits for Kafka's confirmation (docs/04-low-level-design.md §2).
 * Waiting blocks only this request's virtual thread.
 *
 * <p>Durability comes from the producer settings in application.yaml: {@code acks=all} with topics at
 * {@code min.insync.replicas=2} means a confirmed write is on at least 2 brokers; idempotence stops the producer's
 * own retries from writing a record twice.
 *
 * <p>A failure here is not always proof that nothing was written (the broker may have stored the record and the
 * acknowledgement got lost). That is why the client is told to retry, and why a retried request with an
 * idempotency key produces the same eventId: a second copy is then harmless.
 */
@Component
public class EventPublisher {

    /** Extra wait beyond the producer's delivery timeout, so we read the producer's final verdict. */
    private static final Duration MARGIN = Duration.ofSeconds(1);

    private final KafkaTemplate<String, byte[]> kafka;
    private final MessageCodec codec;
    private final Duration wait;

    public EventPublisher(KafkaTemplate<String, byte[]> kafka, MessageCodec codec, IngestProperties properties) {
        this.kafka = kafka;
        this.codec = codec;
        this.wait = properties.publishTimeout().plus(MARGIN);
    }

    /**
     * @throws IngestExceptions.PublishFailed if Kafka did not confirm
     */
    public void publish(EventMessage event) {
        try {
            // Keyed by appId: an app's events stay in order on one partition.
            kafka.send(Topics.EVENTS, event.appId().toString(), codec.toBytes(event))
                    .get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IngestExceptions.PublishFailed(e);
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            // RuntimeException: send() itself throws when it can't get metadata within max.block.ms.
            throw new IngestExceptions.PublishFailed(e);
        }
    }
}
