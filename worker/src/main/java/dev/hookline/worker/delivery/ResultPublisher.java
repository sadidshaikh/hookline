package dev.hookline.worker.delivery;

import dev.hookline.common.messages.AttemptMessage;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.topics.Topics;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes the results of a try and waits until Kafka confirms them. A record's offset is marked done only after
 * this returns, so a result is never lost: if Kafka is down, this keeps retrying (the partition's commit waits and
 * its window eventually pauses it); if the worker stops first, the record is read again by the next owner.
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

    /** @throws InterruptedException if the worker is shutting down; the record is then left for the next owner */
    public void publish(AttemptMessage attempt) throws InterruptedException {
        byte[] value = codec.toBytes(attempt);
        String key = attempt.deliveryId().toString();
        long backoffMs = 200;
        while (true) {
            try {
                kafka.send(Topics.ATTEMPTS, key, value).get(10, TimeUnit.SECONDS);
                return;
            } catch (ExecutionException | TimeoutException e) {
                log.warn("Publishing attempt {} failed, retrying in {} ms: {}", attempt.attemptId(), backoffMs,
                        e.getMessage());
                Thread.sleep(backoffMs);
                backoffMs = Math.min(backoffMs * 2, MAX_BACKOFF.toMillis());
            }
        }
    }
}
