package dev.hookline.worker.config;

import dev.hookline.common.messages.MessageCodec;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultAfterRollbackProcessor;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.transaction.KafkaTransactionManager;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Kafka wiring for the worker, built explicitly because the worker needs two different setups side by side:
 *
 * <ul>
 *   <li><b>Fan-out</b> (ADR-007): transactional. The deliveries it produces and the offsets of the events it consumed
 *       commit together, or not at all. A crash mid-batch leaves no visible deliveries and the batch runs again.</li>
 *   <li><b>History writer</b> (ADR-004): not transactional. It writes to Postgres, then commits offsets; a crash
 *       between the two re-writes the batch, which the idempotent upserts absorb.</li>
 * </ul>
 *
 * <p>Both read with {@code isolation.level=read_committed}, so they never see deliveries from an aborted fan-out.
 * Neither ever skips a record because of a failure: a failing batch is retried with backoff until it succeeds
 * (Postgres down = the backlog waits in Kafka). Records that can't be parsed are not failures of this kind; the
 * listeners send those to {@code hookline.poison} themselves.
 */
@Configuration
@EnableConfigurationProperties(WorkerProperties.class)
public class KafkaConfig {

    private final String bootstrapServers;
    private final WorkerProperties properties;

    public KafkaConfig(@Value("${spring.kafka.bootstrap-servers}") String bootstrapServers, WorkerProperties properties) {
        this.bootstrapServers = bootstrapServers;
        this.properties = properties;
    }

    @Bean
    MessageCodec messageCodec() {
        return new MessageCodec();
    }

    // ---------- producers ----------

    private Map<String, Object> producerConfig() {
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        config.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        config.put(ProducerConfig.BATCH_SIZE_CONFIG, 64 * 1024);
        return config;
    }

    /** Transactional producers for fan-out. The prefix is unique per instance (Spring Kafka EOS mode V2). */
    @Bean
    DefaultKafkaProducerFactory<String, byte[]> fanoutProducerFactory() {
        Map<String, Object> config = producerConfig();
        // If this process dies mid-transaction, the transaction stays open until this timeout, and read_committed
        // readers can't read past it on those partitions (deliveries stall). The default is 60 s; a fan-out batch
        // takes milliseconds, so 10 s bounds the stall without risking healthy transactions.
        config.put(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG, 10_000);
        DefaultKafkaProducerFactory<String, byte[]> factory = new DefaultKafkaProducerFactory<>(config);
        factory.setTransactionIdPrefix("hookline-fanout-" + properties.worker().instanceId() + "-");
        return factory;
    }

    @Bean
    KafkaTemplate<String, byte[]> fanoutTemplate(DefaultKafkaProducerFactory<String, byte[]> fanoutProducerFactory) {
        return new KafkaTemplate<>(fanoutProducerFactory);
    }

    @Bean
    KafkaTransactionManager<String, byte[]> fanoutTransactionManager(
            DefaultKafkaProducerFactory<String, byte[]> fanoutProducerFactory) {
        return new KafkaTransactionManager<>(fanoutProducerFactory);
    }

    /** Plain (non-transactional) producer, for writing unreadable records to {@code hookline.poison}. */
    @Bean
    KafkaTemplate<String, byte[]> plainTemplate() {
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(producerConfig()));
    }

    // ---------- consumers ----------

    private ConsumerFactory<String, byte[]> consumerFactory(int maxPollRecords) {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        // Bytes in, parsed by the listener: a malformed record can then be routed to poison instead of
        // failing inside the deserializer.
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        return new DefaultKafkaConsumerFactory<>(config);
    }

    /** Retry forever: 200 ms, doubling, capped at 10 s between tries. */
    private static BackOff retryForever() {
        ExponentialBackOff backOff = new ExponentialBackOff(200, 2.0);
        backOff.setMaxInterval(10_000);
        backOff.setMaxElapsedTime(Long.MAX_VALUE);
        backOff.setMaxAttempts(Integer.MAX_VALUE);
        return backOff;
    }

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, byte[]> fanoutContainerFactory(
            KafkaTransactionManager<String, byte[]> fanoutTransactionManager) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, byte[]>();
        factory.setConsumerFactory(consumerFactory(500));
        factory.setBatchListener(true);
        factory.setConcurrency(properties.worker().fanout().concurrency());
        // The container begins a Kafka transaction before calling the listener and commits it (with the consumed
        // offsets) after the listener returns.
        factory.getContainerProperties().setKafkaAwareTransactionManager(fanoutTransactionManager);
        // On failure the transaction is rolled back and the whole batch is fetched again. Spring's default gives
        // up after 10 tries; fan-out must never drop an event, so retry forever with backoff instead.
        factory.setAfterRollbackProcessor(new DefaultAfterRollbackProcessor<>(retryForever()));
        return factory;
    }

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, byte[]> historyContainerFactory() {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, byte[]>();
        factory.setConsumerFactory(consumerFactory(properties.worker().history().maxBatch()));
        factory.setBatchListener(true);
        factory.setConcurrency(properties.worker().history().concurrency());
        // A failed batch (e.g. Postgres down) is retried as a whole, forever; offsets are committed only after
        // the listener returns, i.e. after the database commit.
        factory.setCommonErrorHandler(new DefaultErrorHandler(retryForever()));
        return factory;
    }
}
