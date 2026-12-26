package dev.hookline.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import dev.hookline.common.ids.Ids;
import dev.hookline.common.messages.DeadReason;
import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.messages.Messages;
import dev.hookline.common.signing.WebhookSecret;
import dev.hookline.common.topics.Topics;
import dev.hookline.worker.delivery.StubReceiver.Response;
import java.net.ServerSocket;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * One test per row of the classification table (docs/04-low-level-design.md §4.6), the M6 done-when.
 *
 * <p>The whole worker runs against real Kafka, Postgres and Redis in containers: a {@link DeliveryMessage} goes onto
 * {@code hookline.deliveries}, the delivery engine sends it to a {@link StubReceiver}, and the test reads the result
 * where a tenant would see it, in the {@code deliveries} and {@code attempts} tables written by the history writer.
 * Retry delays are 200 ms … 1 s so a full ladder takes about 3 s.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "hookline.ssrf.allowed-hosts=localhost",
        "hookline.retry.delays=200ms,400ms,600ms,800ms,1000ms",
        "hookline.deferred.delay=200ms",
        "hookline.worker.delivery.consumers=2",
        "hookline.worker.delivery.commit-interval=200ms",
        "hookline.worker.delivery.total-timeout=1s",
        "hookline.worker.delivery.connect-timeout=1s",
        "spring.flyway.locations=filesystem:../api/src/main/resources/db/migration",
})
@Testcontainers
class DeliveryRulesIntegrationTest {

    private static final List<Duration> DELAYS = List.of(Duration.ofMillis(200), Duration.ofMillis(400),
            Duration.ofMillis(600), Duration.ofMillis(800), Duration.ofMillis(1000));

    @Container
    static final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.3.2");

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.7");

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:8.8.6").withExposedPorts(6379);

    static StubReceiver receiver;

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        // Set as properties, not @ServiceConnection: KafkaConfig and DeliveryEngine read this property directly.
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    /** Topics exist before the worker subscribes, with a few partitions each, as create-topics.sh makes them. */
    @BeforeAll
    static void setUp() throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                kafka.getBootstrapServers()))) {
            List<NewTopic> topics = new ArrayList<>();
            for (String name : List.of(Topics.EVENTS, Topics.DELIVERIES, Topics.retry(1), Topics.retry(2),
                    Topics.retry(3), Topics.retry(4), Topics.retry(5), Topics.DEFERRED, Topics.DLQ,
                    Topics.ATTEMPTS, Topics.POISON)) {
                topics.add(new NewTopic(name, 3, (short) 1));
            }
            admin.createTopics(topics).all().get(30, TimeUnit.SECONDS);
        }
        receiver = new StubReceiver();
    }

    @AfterAll
    static void tearDown() {
        receiver.close();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    @Qualifier("plainTemplate")
    KafkaTemplate<String, byte[]> kafkaTemplate;

    @Autowired
    MessageCodec codec;

    @MockitoSpyBean
    WebhookHttpClient http;

    private UUID tenantId;
    private UUID appId;

    @BeforeEach
    void tenantAndApp() {
        tenantId = Ids.newV7();
        appId = Ids.newV7();
        jdbc.update("insert into tenants (id, name, api_key_hash) values (?, 'test', ?)", tenantId,
                tenantId.toString());
        jdbc.update("insert into applications (id, tenant_id, uid, name) values (?, ?, 'app', 'app')", appId,
                tenantId);
    }

    // ---------- one test per row of 04-LLD §4.6 ----------

    @Test
    void success2xx_isDone() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("ok", secret, Response.status(200)), secret, "active");

        UUID delivery = send(endpoint);

        Result result = awaitFinal(delivery);
        assertThat(result.status).isEqualTo("succeeded");
        assertThat(result.outcomes()).containsExactly("SUCCEEDED");
        assertThat(result.attempts.getFirst().statusCode).isEqualTo(200);
        assertThat(receiver.requests("ok")).singleElement().satisfies(request -> {
            assertThat(request.verified()).as("signature verified").isTrue();
            assertThat(request.webhookId()).isEqualTo(delivery.toString());
        });
    }

    @Test
    void gone410_isDeadAndDisablesTheEndpoint() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("gone", secret, Response.status(410)), secret, "active");

        Result result = awaitFinal(send(endpoint));

        assertThat(result.status).isEqualTo("dead");
        assertThat(result.deadReason).isEqualTo("gone");
        assertThat(result.outcomes()).containsExactly("GONE");
        assertThat(jdbc.queryForMap("select status, disabled_reason from endpoints where id = ?", endpoint))
                .containsEntry("status", "disabled").containsEntry("disabled_reason", "gone");
    }

    @Test
    void rateLimited429_retriesNoEarlierThanRetryAfter() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("limited", secret,
                Response.status(429, "Retry-After", "1"), Response.status(200)), secret, "active");

        UUID delivery = send(endpoint);

        Result result = awaitFinal(delivery);
        assertThat(result.status).isEqualTo("succeeded");
        assertThat(result.outcomes()).containsExactly("RATE_LIMITED", "SUCCEEDED");
        // Retry-After 1 s → tier 5, the smallest whose delay (1 s) covers it; not tier 1 (200 ms).
        DeliveryMessage retry = awaitMessage(Topics.retry(5), delivery);
        assertThat(retry.tier()).isEqualTo(5);
        assertThat(retry.attemptNo()).isEqualTo(2);
        assertThat(result.gap(1)).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void redirect3xx_isClientErrorAndNotFollowed() {
        WebhookSecret secret = WebhookSecret.generate();
        String target = receiver.endpoint("redirect-target", secret, Response.status(200));
        UUID endpoint = endpoint(receiver.endpoint("redirect", secret,
                Response.status(302, "Location", target), Response.status(200)), secret, "active");

        Result result = awaitFinal(send(endpoint));

        assertThat(result.outcomes()).containsExactly("CLIENT_ERROR", "SUCCEEDED");
        assertThat(result.attempts.getFirst().statusCode).isEqualTo(302);
        assertThat(receiver.requests("redirect-target")).as("redirect not followed").isEmpty();
    }

    @Test
    void clientError4xx_goesThroughEveryTierInOrderThenTheDlq() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("bad-request", secret, Response.status(400)), secret, "active");

        UUID delivery = send(endpoint);

        Result result = awaitFinal(delivery);
        assertThat(result.status).isEqualTo("dead");
        assertThat(result.deadReason).isEqualTo("exhausted");
        assertThat(result.outcomes()).containsExactly("CLIENT_ERROR", "CLIENT_ERROR", "CLIENT_ERROR",
                "CLIENT_ERROR", "CLIENT_ERROR", "CLIENT_ERROR");
        for (int tier = 1; tier <= 5; tier++) {
            assertThat(result.gap(tier)).as("try of tier %d never early", tier)
                    .isGreaterThanOrEqualTo(DELAYS.get(tier - 1));
        }
        for (int tier = 1; tier <= 5; tier++) {
            assertThat(awaitMessage(Topics.retry(tier), delivery).attemptNo()).isEqualTo(tier + 1);
        }
        DeliveryMessage dead = awaitMessage(Topics.DLQ, delivery);
        assertThat(dead.deadReason()).isEqualTo(DeadReason.EXHAUSTED);
        assertThat(dead.tier()).isEqualTo(5);
        assertThat(dead.attemptNo()).isEqualTo(6);
    }

    @Test
    void serverError5xx_retriesUntilSuccess() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("flaky", secret,
                Response.status(503), Response.status(503), Response.status(200)), secret, "active");

        Result result = awaitFinal(send(endpoint));

        assertThat(result.status).isEqualTo("succeeded");
        assertThat(result.outcomes()).containsExactly("SERVER_ERROR", "SERVER_ERROR", "SUCCEEDED");
        assertThat(result.attempts).extracting(a -> a.statusCode).containsExactly(503, 503, 200);
    }

    @Test
    void timeout_isCutAtTheTotalDeadline() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("hang", secret,
                Response.hang(Duration.ofSeconds(5)), Response.status(200)), secret, "active");

        Result result = awaitFinal(send(endpoint));

        assertThat(result.outcomes()).containsExactly("TIMEOUT", "SUCCEEDED");
        assertThat(result.attempts.getFirst().latencyMs).as("cut at the 1 s test deadline").isBetween(900, 2000);
    }

    @Test
    void connectionRefused_isNetworkErrorUntilExhausted() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        UUID endpoint = endpoint("http://localhost:" + closedPort + "/nobody", WebhookSecret.generate(), "active");

        Result result = awaitFinal(send(endpoint));

        assertThat(result.status).isEqualTo("dead");
        assertThat(result.deadReason).isEqualTo("exhausted");
        assertThat(result.outcomes()).hasSize(6).containsOnly("NETWORK_ERROR");
    }

    @Test
    void blockedAddress_isDeadWithoutACall() {
        WebhookSecret secret = WebhookSecret.generate();
        receiver.endpoint("blocked", secret, Response.status(200));
        // 127.0.0.1 is not on the allow-list (only "localhost" is), so the resolver refuses it.
        UUID endpoint = endpoint("http://127.0.0.1:" + receiver.port() + "/blocked", secret, "active");

        Result result = awaitFinal(send(endpoint));

        assertThat(result.status).isEqualTo("dead");
        assertThat(result.deadReason).isEqualTo("ssrf_blocked");
        assertThat(result.outcomes()).containsExactly("BLOCKED");
        assertThat(receiver.requests("blocked")).isEmpty();
    }

    @Test
    void circuitOpen_skipsTriesWithoutCalling() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("down", secret, Response.status(503)), secret, "active");

        // 10 consecutive failures open the circuit (for 60 s at the default settings).
        List<UUID> first = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            first.add(send(endpoint));
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "select count(*) from attempts where endpoint_id = ? and attempt_no = 1", Integer.class,
                endpoint) == 10);

        UUID skipped = send(endpoint);

        Result result = awaitFinal(skipped);
        assertThat(result.status).isEqualTo("dead");
        assertThat(result.deadReason).isEqualTo("exhausted");
        assertThat(result.outcomes()).hasSize(6).containsOnly("SKIPPED_CIRCUIT_OPEN");
        assertThat(receiver.requests("down")).hasSize(10)
                .noneMatch(r -> skipped.toString().equals(r.webhookId()));
    }

    @Test
    void endpointDisabled_isDeadWithoutACall() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("disabled", secret, Response.status(200)), secret, "disabled");

        Result result = awaitFinal(send(endpoint));

        assertThat(result.status).isEqualTo("dead");
        assertThat(result.deadReason).isEqualTo("endpoint_disabled");
        assertThat(result.outcomes()).containsExactly("ENDPOINT_DISABLED");
        assertThat(receiver.requests("disabled")).isEmpty();
    }

    @Test
    void endpointDeleted_isDead() {
        UUID neverExisted = Ids.newV7();

        Result result = awaitFinal(send(neverExisted));

        assertThat(result.status).isEqualTo("dead");
        assertThat(result.deadReason).isEqualTo("endpoint_deleted");
        assertThat(result.outcomes()).containsExactly("ENDPOINT_DELETED");
    }

    @Test
    void bugInHookline_isInternalErrorAfterThreeInPlaceRetries() {
        WebhookSecret secret = WebhookSecret.generate();
        UUID endpoint = endpoint(receiver.endpoint("bug", secret, Response.status(200)), secret, "active");
        AtomicInteger thrown = new AtomicInteger();
        doAnswer(call -> {
            URI url = call.getArgument(0);
            if (url.getPath().equals("/bug") && thrown.getAndIncrement() < 3) {
                throw new IllegalArgumentException("simulated bug");
            }
            return call.callRealMethod();
        }).when(http).post(any(), any(), any());

        Result result = awaitFinal(send(endpoint));

        assertThat(thrown.get()).as("3 in-place tries, then the real call on tier 1").isEqualTo(4);
        assertThat(result.outcomes()).containsExactly("INTERNAL_ERROR", "SUCCEEDED");
        assertThat(result.attempts.getFirst().error).contains("simulated bug");
        assertThat(result.status).isEqualTo("succeeded");
    }

    // ---------- helpers ----------

    private UUID endpoint(String url, WebhookSecret secret, String status) {
        UUID id = Ids.newV7();
        jdbc.update("""
                insert into endpoints (id, tenant_id, app_id, url, secret, status, disabled_reason)
                values (?, ?, ?, ?, ?, ?, ?)
                """, id, tenantId, appId, url, secret.encoded(), status, "disabled".equals(status) ? "manual" : null);
        return id;
    }

    /** A first try for a new event, as fan-out would publish it. */
    private UUID send(UUID endpointId) {
        UUID eventId = Ids.newV7();
        UUID deliveryId = Ids.deliveryId(eventId, endpointId);
        DeliveryMessage message = new DeliveryMessage(Messages.VERSION, deliveryId, eventId, tenantId, appId,
                endpointId, "order.created", JsonNodeFactory.instance.objectNode().put("n", 1), Instant.now(), 0, 1,
                0, null, null);
        try {
            kafkaTemplate.send(Topics.DELIVERIES, endpointId.toString(), codec.toBytes(message))
                    .get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return deliveryId;
    }

    record Attempt(int attemptNo, String outcome, Integer statusCode, Integer latencyMs, String error,
                   Instant startedAt) {
    }

    record Result(String status, String deadReason, List<Attempt> attempts) {
        List<String> outcomes() {
            return attempts.stream().map(Attempt::outcome).toList();
        }

        /** Time from the start of try {@code n} (0-based) to the start of the next one. */
        Duration gap(int next) {
            return Duration.between(attempts.get(next - 1).startedAt, attempts.get(next).startedAt);
        }
    }

    /** Waits until the delivery is succeeded or dead and every attempt row is written. */
    private Result awaitFinal(UUID deliveryId) {
        return await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100))
                .until(() -> read(deliveryId), found -> found.isPresent()
                        && List.of("succeeded", "dead").contains(found.get().status)
                        && found.get().attempts.size() == attemptCount(deliveryId))
                .orElseThrow();
    }

    private int attemptCount(UUID deliveryId) {
        return jdbc.queryForObject("select attempt_count from deliveries where id = ?", Integer.class, deliveryId);
    }

    private Optional<Result> read(UUID deliveryId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select status, dead_reason from deliveries where id = ?", deliveryId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        List<Attempt> attempts = jdbc.query("""
                        select attempt_no, outcome, status_code, latency_ms, error, started_at
                        from attempts where delivery_id = ? order by attempt_no
                        """,
                (rs, n) -> new Attempt(rs.getInt("attempt_no"), rs.getString("outcome"),
                        (Integer) rs.getObject("status_code"), (Integer) rs.getObject("latency_ms"),
                        rs.getString("error"), rs.getObject("started_at", Timestamp.class).toInstant()),
                deliveryId);
        return Optional.of(new Result((String) rows.getFirst().get("status"),
                (String) rows.getFirst().get("dead_reason"), attempts));
    }

    /** Reads {@code topic} from the beginning until a message for the delivery shows up. */
    private DeliveryMessage awaitMessage(String topic, UUID deliveryId) {
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class))) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> record : consumer.poll(Duration.ofMillis(200))) {
                    DeliveryMessage message = codec.fromBytes(record.value(), DeliveryMessage.class);
                    if (message.deliveryId().equals(deliveryId)) {
                        return message;
                    }
                }
            }
        }
        throw new AssertionError("no message on " + topic + " for " + deliveryId);
    }
}
