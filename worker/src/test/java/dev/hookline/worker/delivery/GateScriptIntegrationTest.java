package dev.hookline.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import dev.hookline.common.ids.Ids;
import dev.hookline.worker.config.WorkerProperties;
import dev.hookline.worker.delivery.Classification.CircuitSignal;
import dev.hookline.worker.delivery.Gate.Decision;
import dev.hookline.worker.delivery.Gate.Decision.Kind;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The gate and result Lua scripts against a real Redis (docs/04-low-level-design.md §4.5, docs/06 §1). Timings are
 * shrunk so the state machine can be walked in milliseconds: threshold 3 failures, open for 500 ms (doubling, max
 * 2 s), probe timeout 300 ms, lease 300 ms, in-flight cap 3. Each test uses a fresh endpoint id, so its keys are its
 * own.
 */
@Testcontainers
class GateScriptIntegrationTest {

    private static final int RATE = 1000;

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:8.8.6").withExposedPorts(6379);

    static LettuceConnectionFactory connections;
    static StringRedisTemplate template;
    static Gate gate;

    @BeforeAll
    static void connect() {
        connections = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        connections.afterPropertiesSet();
        connections.start();
        template = new StringRedisTemplate(connections);
        gate = gate(3, 1);
    }

    @AfterAll
    static void disconnect() {
        connections.destroy();
    }

    private static Gate gate(int inflightCap, int burstSeconds) {
        WorkerProperties properties = new WorkerProperties(null, null, null, null, null,
                new WorkerProperties.Endpoint(inflightCap, burstSeconds, Duration.ofMillis(300), Duration.ofSeconds(1)),
                new WorkerProperties.Circuit(3, Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofMillis(300)));
        return new Gate(template, properties);
    }

    /** One call through the gate that reports {@code signal}. */
    private static void call(UUID endpoint, CircuitSignal signal) {
        UUID attempt = Ids.newV7();
        assertThat(gate.acquire(endpoint, RATE, attempt).kind()).isIn(Kind.OK, Kind.PROBE);
        gate.release(endpoint, attempt, signal);
    }

    private static Decision acquire(UUID endpoint, UUID attempt) {
        return gate.acquire(endpoint, RATE, attempt);
    }

    private static String state(UUID endpoint) {
        Object state = template.opsForHash().get("ep:{" + endpoint + "}:cb", "state");
        return state == null ? "closed" : state.toString();
    }

    private static long inflight(UUID endpoint) {
        return template.opsForZSet().zCard("ep:{" + endpoint + "}:inflight");
    }

    // ---------- circuit breaker ----------

    @Test
    void opensAfterThresholdConsecutiveFailures() {
        UUID endpoint = Ids.newV7();
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.FAILURE);
        assertThat(state(endpoint)).isEqualTo("closed");

        call(endpoint, CircuitSignal.FAILURE);

        Decision decision = acquire(endpoint, Ids.newV7());
        assertThat(decision.kind()).isEqualTo(Kind.OPEN);
        assertThat(decision.millis()).isBetween(1L, 500L);
    }

    @Test
    void successResetsTheFailureCount() {
        UUID endpoint = Ids.newV7();
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.SUCCESS);
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.FAILURE);

        assertThat(state(endpoint)).isEqualTo("closed");
    }

    @Test
    void neutralNeitherCountsNorResets() {
        UUID endpoint = Ids.newV7();
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.NEUTRAL);
        assertThat(state(endpoint)).isEqualTo("closed");

        call(endpoint, CircuitSignal.FAILURE);

        assertThat(state(endpoint)).isEqualTo("open");
    }

    @Test
    void afterTheOpenTimeExactlyOneProbeGoesThroughAndItsSuccessCloses() throws InterruptedException {
        UUID endpoint = open();
        Thread.sleep(550);

        UUID probe = Ids.newV7();
        assertThat(acquire(endpoint, probe).kind()).isEqualTo(Kind.PROBE);
        assertThat(acquire(endpoint, Ids.newV7()).kind()).as("second caller while the probe is out")
                .isEqualTo(Kind.OPEN);

        gate.release(endpoint, probe, CircuitSignal.SUCCESS);

        assertThat(state(endpoint)).isEqualTo("closed");
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK);
    }

    @Test
    void aFailedProbeReopensForTwiceAsLong() throws InterruptedException {
        UUID endpoint = open();
        Thread.sleep(550);
        UUID probe = Ids.newV7();
        assertThat(acquire(endpoint, probe).kind()).isEqualTo(Kind.PROBE);

        gate.release(endpoint, probe, CircuitSignal.FAILURE);

        Decision decision = acquire(endpoint, Ids.newV7());
        assertThat(decision.kind()).isEqualTo(Kind.OPEN);
        assertThat(decision.millis()).as("open for 2 × 500 ms").isBetween(501L, 1000L);
    }

    @Test
    void aProbeThatNeverReportsIsReplacedAfterItsTimeout() throws InterruptedException {
        UUID endpoint = open();
        Thread.sleep(550);
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.PROBE); // its worker "dies"

        Thread.sleep(350);

        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.PROBE);
    }

    @Test
    void resultsOfCallsStartedBeforeTheCircuitOpenedAreIgnored() {
        UUID endpoint = Ids.newV7();
        UUID straggler = Ids.newV7();
        assertThat(acquire(endpoint, straggler).kind()).isEqualTo(Kind.OK);
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.FAILURE);
        call(endpoint, CircuitSignal.FAILURE);

        gate.release(endpoint, straggler, CircuitSignal.SUCCESS);

        assertThat(state(endpoint)).isEqualTo("open");
    }

    @Test
    void aRefusedCallTakesNoLease() {
        UUID endpoint = open();

        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OPEN);

        assertThat(inflight(endpoint)).isZero();
    }

    // ---------- in-flight leases ----------

    @Test
    void theInflightCapDefersAndAReleaseFreesASlot() {
        UUID endpoint = Ids.newV7();
        UUID first = Ids.newV7();
        assertThat(acquire(endpoint, first).kind()).isEqualTo(Kind.OK);
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK);
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK);

        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.DEFER);

        gate.release(endpoint, first, CircuitSignal.SUCCESS);
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK);
    }

    @Test
    void anExpiredLeaseFreesItsSlot() throws InterruptedException {
        UUID endpoint = Ids.newV7();
        for (int i = 0; i < 3; i++) {
            assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK); // never released
        }
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.DEFER);

        Thread.sleep(350);

        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK);
    }

    // ---------- token bucket ----------

    @Test
    void theBucketAllowsTheBurstThenRefillsAtTheRate() throws InterruptedException {
        Gate limited = gate(100, 2); // rate 2/s, burst = 2 s × 2/s = 4
        UUID endpoint = Ids.newV7();
        for (int i = 0; i < 4; i++) {
            assertThat(limited.acquire(endpoint, 2, Ids.newV7()).kind()).as("burst call %d", i).isEqualTo(Kind.OK);
        }

        Decision wait = limited.acquire(endpoint, 2, Ids.newV7());
        assertThat(wait.kind()).isEqualTo(Kind.WAIT);
        assertThat(wait.millis()).as("one token every 500 ms").isBetween(1L, 500L);

        Thread.sleep(wait.millis() + 20);
        assertThat(limited.acquire(endpoint, 2, Ids.newV7()).kind()).isEqualTo(Kind.OK);
        assertThat(limited.acquire(endpoint, 2, Ids.newV7()).kind()).isEqualTo(Kind.WAIT);
    }

    // ---------- same attempt again (the worker re-runs the gate when Redis's reply timed out) ----------

    @Test
    void aReRunAtTheCapRepeatsOkInsteadOfDeferringOnItsOwnLease() {
        UUID endpoint = Ids.newV7();
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK);
        assertThat(acquire(endpoint, Ids.newV7()).kind()).isEqualTo(Kind.OK);
        UUID last = Ids.newV7();
        assertThat(acquire(endpoint, last).kind()).isEqualTo(Kind.OK); // its reply "timed out"

        assertThat(acquire(endpoint, last).kind()).as("re-run of the attempt holding the 3rd lease")
                .isEqualTo(Kind.OK);
        assertThat(inflight(endpoint)).as("still one lease per attempt").isEqualTo(3);

        gate.release(endpoint, last, CircuitSignal.SUCCESS);
        assertThat(inflight(endpoint)).as("the re-run's call frees its lease").isEqualTo(2);
    }

    @Test
    void aReRunTakesNoSecondToken() {
        Gate limited = gate(100, 2); // rate 2/s, burst 4
        UUID endpoint = Ids.newV7();
        UUID attempt = Ids.newV7();
        for (int i = 0; i < 4; i++) {
            assertThat(limited.acquire(endpoint, 2, attempt).kind()).as("run %d of the same attempt", i)
                    .isEqualTo(Kind.OK);
        }

        for (int i = 0; i < 3; i++) {
            assertThat(limited.acquire(endpoint, 2, Ids.newV7()).kind()).as("new attempt %d", i).isEqualTo(Kind.OK);
        }
        assertThat(limited.acquire(endpoint, 2, Ids.newV7()).kind()).as("burst used up").isEqualTo(Kind.WAIT);
    }

    @Test
    void aReRunOfTheProbeIsStillTheProbe() throws InterruptedException {
        UUID endpoint = open();
        Thread.sleep(550);
        UUID probe = Ids.newV7();
        assertThat(acquire(endpoint, probe).kind()).isEqualTo(Kind.PROBE);

        assertThat(acquire(endpoint, probe).kind()).as("re-run of the probe").isEqualTo(Kind.PROBE);
        assertThat(acquire(endpoint, Ids.newV7()).kind()).as("anyone else").isEqualTo(Kind.OPEN);

        gate.release(endpoint, probe, CircuitSignal.SUCCESS);
        assertThat(state(endpoint)).isEqualTo("closed");
    }

    /** Three failures in a row: the circuit is open for 500 ms. */
    private static UUID open() {
        UUID endpoint = Ids.newV7();
        for (int i = 0; i < 3; i++) {
            call(endpoint, CircuitSignal.FAILURE);
        }
        assertThat(state(endpoint)).isEqualTo("open");
        return endpoint;
    }
}
