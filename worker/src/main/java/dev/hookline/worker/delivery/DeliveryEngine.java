package dev.hookline.worker.delivery;

import dev.hookline.common.topics.Topics;
import dev.hookline.worker.config.WorkerProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.ToIntFunction;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Starts and stops the delivery consumer loops with the application.
 *
 * <p>Stops first on shutdown (highest phase), while Kafka producers and the database are still up, so in-flight
 * records can finish and publish their results: on SIGTERM each loop stops polling, waits up to 20 s for its
 * in-flight records, commits and leaves the group (04-LLD §4.9).
 */
@Component
public class DeliveryEngine implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DeliveryEngine.class);

    /** One consumer group reads the first tries, every retry tier and the deferred topic (04-LLD §4). */
    private static final List<String> TOPICS = List.of(Topics.DELIVERIES, Topics.retry(1), Topics.retry(2),
            Topics.retry(3), Topics.retry(4), Topics.retry(5), Topics.DEFERRED);

    private final String bootstrapServers;
    private final WorkerProperties.Delivery config;
    private final DeliveryProcessor processor;
    private final List<DeliveryConsumerLoop> loops = new CopyOnWriteArrayList<>(); // read by metrics scrapes
    private final Timer retryLateness;
    private ExecutorService workers;
    private volatile boolean running;

    public DeliveryEngine(@Value("${spring.kafka.bootstrap-servers}") String bootstrapServers,
                          WorkerProperties properties, DeliveryProcessor processor, MeterRegistry meters) {
        this.bootstrapServers = bootstrapServers;
        this.config = properties.worker().delivery();
        this.processor = processor;
        this.retryLateness = Timer.builder("hookline.delivery.retry.lateness")
                .description("How long after its due time a retry or deferred try started").register(meters);
        registerGauges(meters);
    }

    /** Engine state for the dashboard (M7), summed over this instance's consumer loops. */
    private void registerGauges(MeterRegistry meters) {
        Gauge.builder("hookline.delivery.inflight", () -> sum(DeliveryConsumerLoop.Stats::inFlight))
                .description("Records started and not yet finished").register(meters);
        Gauge.builder("hookline.delivery.paused.partitions", () -> sum(DeliveryConsumerLoop.Stats::pausedWindowFull))
                .tag("reason", "window_full").description("Partitions paused by backpressure").register(meters);
        Gauge.builder("hookline.delivery.paused.partitions", () -> sum(DeliveryConsumerLoop.Stats::pausedNotDue))
                .tag("reason", "not_due").description("Partitions waiting for a retry's due time").register(meters);
        Gauge.builder("hookline.delivery.lag.age", this::lagAgeSeconds).baseUnit("seconds")
                .description("Age of the oldest unfinished first try: how far behind delivery is (05 §2)")
                .register(meters);
    }

    private int sum(ToIntFunction<DeliveryConsumerLoop.Stats> field) {
        return loops.stream().mapToInt(loop -> field.applyAsInt(loop.stats())).sum();
    }

    private double lagAgeSeconds() {
        long oldest = loops.stream().mapToLong(loop -> loop.stats().oldestTimestamp()).min().orElse(Long.MAX_VALUE);
        return oldest == Long.MAX_VALUE ? 0 : Math.max(0, System.currentTimeMillis() - oldest) / 1000.0;
    }

    private KafkaConsumer<String, byte[]> newConsumer(int index) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "delivery");
        props.put(ConsumerConfig.CLIENT_ID_CONFIG, "delivery-" + index);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        // Fan-out writes deliveries in transactions; never act on an aborted one.
        props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, config.maxPollRecords());
        // A rebalance moves only the partitions that must move; the others keep working.
        props.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, CooperativeStickyAssignor.class.getName());
        return new KafkaConsumer<>(props);
    }

    @Override
    public void start() {
        workers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("delivery-", 0).factory());
        for (int i = 0; i < config.consumers(); i++) {
            String name = "delivery-" + i;
            DeliveryConsumerLoop loop = new DeliveryConsumerLoop(name, newConsumer(i), TOPICS,
                    processor::process, workers, config.window(), config.commitInterval(), config.shutdownGrace(),
                    retryLateness);
            loops.add(loop);
            Thread.ofPlatform().name(name).start(loop);
        }
        running = true;
        log.info("Delivery engine started with {} consumers on {}", config.consumers(), TOPICS);
    }

    @Override
    public void stop() {
        loops.forEach(DeliveryConsumerLoop::stop);
        Duration wait = config.shutdownGrace().plusSeconds(5);
        for (DeliveryConsumerLoop loop : loops) {
            try {
                if (!loop.awaitStopped(wait)) {
                    log.warn("A delivery consumer did not stop within {}", wait);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        workers.shutdownNow(); // interrupts anything still running; those records are re-read by the next owner
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        loops.clear();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Highest phase: stopped first, started last. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
