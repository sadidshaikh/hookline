package dev.hookline.worker.kafka;

import dev.hookline.common.topics.Topics;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Sends a record that can't be parsed to {@code hookline.poison}, unchanged, with headers saying where it came from
 * and why. Waits for Kafka's confirmation: the record is only skipped once a copy is safely stored.
 */
@Component
public class PoisonPublisher {

    private static final Logger log = LoggerFactory.getLogger(PoisonPublisher.class);

    private final KafkaTemplate<String, byte[]> kafka;

    public PoisonPublisher(@Qualifier("plainTemplate") KafkaTemplate<String, byte[]> kafka) {
        this.kafka = kafka;
    }

    public void publish(ConsumerRecord<String, byte[]> record, Exception reason) {
        ProducerRecord<String, byte[]> poison = new ProducerRecord<>(Topics.POISON, record.key(), record.value());
        poison.headers()
                .add("hookline-source-topic", record.topic().getBytes(StandardCharsets.UTF_8))
                .add("hookline-source-partition", Integer.toString(record.partition()).getBytes(StandardCharsets.UTF_8))
                .add("hookline-source-offset", Long.toString(record.offset()).getBytes(StandardCharsets.UTF_8))
                .add("hookline-error", String.valueOf(reason.getMessage()).getBytes(StandardCharsets.UTF_8));
        try {
            kafka.send(poison).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            // Not stored: fail the batch so it is retried, rather than lose the record.
            throw new IllegalStateException("Could not write record to " + Topics.POISON, e);
        }
        log.warn("Unreadable record {}-{}@{} sent to {}: {}", record.topic(), record.partition(), record.offset(),
                Topics.POISON, reason.getMessage());
    }
}
