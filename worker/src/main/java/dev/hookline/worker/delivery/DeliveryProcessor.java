package dev.hookline.worker.delivery;

import dev.hookline.common.ids.Ids;
import dev.hookline.common.messages.AttemptMessage;
import dev.hookline.common.messages.AttemptOutcome;
import dev.hookline.common.messages.DeadReason;
import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.MalformedMessageException;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.messages.Messages;
import dev.hookline.worker.config.WorkerProperties;
import dev.hookline.worker.delivery.Classification.CircuitSignal;
import dev.hookline.worker.delivery.Classification.Routing;
import dev.hookline.worker.delivery.Gate.Decision;
import dev.hookline.worker.delivery.Router.Route;
import dev.hookline.worker.kafka.PoisonPublisher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.stereotype.Component;

/**
 * Handles one record of the delivery topics, start to finish (docs/04-low-level-design.md §4.4), on its own virtual
 * thread. It returns only when the record is fully handled, i.e. its results are confirmed by Kafka; only then does
 * the consumer loop mark the offset done. It throws only when the worker is stopping, which leaves the record for
 * the next owner.
 *
 * <pre>
 * parse ─ malformed ──────────────────────────────────────────────→ hookline.poison
 * look up endpoint ─ deleted / disabled ──────────────────────────→ dead
 * gate (Lua) ─ circuit open ──────────────────────────────────────→ SKIPPED_CIRCUIT_OPEN, next tier
 *            ─ in-flight cap reached, or no token for > 1 s ──────→ hookline.deferred (no attempt recorded)
 *            ─ no token, ≤ 1 s ─→ sleep, gate again
 *            ─ OK ─→ sign + POST → classify → result (Lua) ──────→ Router: done / retry tier / DLQ
 * publish AttemptMessage + routing message, wait for Kafka
 * </pre>
 */
@Component
public class DeliveryProcessor {

    private static final Logger log = LoggerFactory.getLogger(DeliveryProcessor.class);
    private static final int IN_PLACE_RETRIES = 3;
    private static final int SNIPPET_BYTES = 256;
    private static final int MAX_ERROR_CHARS = 500;

    private final MessageCodec codec;
    private final EndpointLookup endpoints;
    private final Gate gate;
    private final WebhookHttpClient http;
    private final ResultClassifier classifier;
    private final Router router;
    private final ResultPublisher results;
    private final PoisonPublisher poison;
    private final Clock clock;
    private final Duration maxGateWait;
    private final Map<AttemptOutcome, Counter> attemptsByOutcome = new EnumMap<>(AttemptOutcome.class);
    private final Counter deferrals;
    private final Counter gateErrors;
    private final Timer httpLatency;
    private final Timer endToEnd;
    private final MeterRegistry meters;

    public DeliveryProcessor(MessageCodec codec, EndpointLookup endpoints, Gate gate, WebhookHttpClient http,
                             ResultClassifier classifier, Router router, ResultPublisher results,
                             PoisonPublisher poison, Clock clock, WorkerProperties properties, MeterRegistry meters) {
        this.codec = codec;
        this.endpoints = endpoints;
        this.gate = gate;
        this.http = http;
        this.classifier = classifier;
        this.router = router;
        this.results = results;
        this.poison = poison;
        this.clock = clock;
        this.maxGateWait = properties.endpoint().maxGateWait();
        for (AttemptOutcome outcome : AttemptOutcome.values()) {
            attemptsByOutcome.put(outcome, Counter.builder("hookline.delivery.attempts")
                    .description("Delivery tries by outcome").tag("outcome", outcome.name()).register(meters));
        }
        this.deferrals = Counter.builder("hookline.delivery.deferred")
                .description("Tries put off because the endpoint was at its in-flight cap or rate limit")
                .register(meters);
        this.gateErrors = Counter.builder("hookline.delivery.gate.errors")
                .description("Gate or result script calls that failed (Redis unreachable)").register(meters);
        this.httpLatency = Timer.builder("hookline.delivery.http")
                .description("Duration of webhook POSTs that got a response or failed on the network")
                .publishPercentileHistogram().register(meters);
        this.endToEnd = Timer.builder("hookline.delivery.e2e.latency")
                .description("Event accepted → 2xx received, first tries of original deliveries only (NFR-3)")
                .publishPercentileHistogram().serviceLevelObjectives(Duration.ofSeconds(2))
                .register(meters);
        this.meters = meters;
    }

    public void process(ConsumerRecord<String, byte[]> record) throws InterruptedException {
        try {
            processRecord(record);
        } finally {
            MDC.clear(); // virtual threads aren't reused, but the MDC must not outlive the record either way
        }
    }

    private void processRecord(ConsumerRecord<String, byte[]> record) throws InterruptedException {
        DeliveryMessage delivery;
        try {
            delivery = codec.fromBytes(record.value(), DeliveryMessage.class);
        } catch (MalformedMessageException e) {
            untilSucceeds("poison " + record.topic() + "-" + record.partition() + "@" + record.offset(),
                    () -> poison.publish(record, e));
            return;
        }
        // Every log line about this record carries its ids (JSON logs, M7). Never the payload or the secret.
        MDC.put("eventId", delivery.eventId().toString());
        MDC.put("deliveryId", delivery.deliveryId().toString());
        MDC.put("endpointId", delivery.endpointId().toString());
        Optional<EndpointConfig> endpoint = lookUp(delivery);
        Instant startedAt = clock.instant();
        Attempt attempt = tryWithInPlaceRetries(delivery, endpoint);
        if (attempt == null) {
            deferrals.increment();
            results.publish(router.defer(delivery, clock.instant()));
            return;
        }
        attemptsByOutcome.get(attempt.classification.outcome()).increment();
        Route route = router.route(delivery, attempt.classification.routing(), clock.instant());
        results.publish(toMessage(delivery, attempt, startedAt, route), route.next());
        recordResult(delivery, attempt, route);
    }

    /**
     * Counted after Kafka confirmed the results, so a record re-run after a crash counts twice at most.
     * End-to-end latency counts only first tries of original deliveries: a retry's latency is mostly its tier delay,
     * and a replay's is however long ago the event happened.
     */
    private void recordResult(DeliveryMessage delivery, Attempt attempt, Route route) {
        if (attempt.classification.outcome() == AttemptOutcome.SUCCEEDED && delivery.attemptNo() == 1
                && delivery.replayNo() == 0) {
            endToEnd.record(Duration.between(delivery.eventCreatedAt(), clock.instant()));
        }
        if (route.deadReason() != null) {
            meters.counter("hookline.delivery.dead", "reason", route.deadReason().name()).increment();
        }
    }

    /** A cache miss while Postgres is down waits and retries; the record is never skipped (05 §1.3). */
    private Optional<EndpointConfig> lookUp(DeliveryMessage delivery) throws InterruptedException {
        AtomicReference<Optional<EndpointConfig>> found = new AtomicReference<>();
        untilSucceeds("endpoint lookup " + delivery.endpointId(), () -> found.set(endpoints.find(delivery.endpointId())));
        return found.get();
    }

    /** What one try produced. {@code http} is null when no call was made. */
    private record Attempt(UUID attemptId, Classification classification, HttpResult http, String internalError) {
    }

    /**
     * An unexpected exception is a Hookline bug. It is retried in place a few times (it may be transient), then
     * recorded as {@code INTERNAL_ERROR} and routed on, so a bug can neither loop forever nor block the partition
     * (05 §1.4).
     *
     * @return the try, or null if it was deferred (nothing sent, nothing to record)
     */
    private Attempt tryWithInPlaceRetries(DeliveryMessage delivery, Optional<EndpointConfig> endpoint)
            throws InterruptedException {
        RuntimeException last = null;
        for (int i = 0; i < IN_PLACE_RETRIES; i++) {
            try {
                return tryOnce(delivery, endpoint);
            } catch (RuntimeException e) {
                last = e;
                log.error("Bug while delivering {} (try {} of {})", delivery.deliveryId(), i + 1, IN_PLACE_RETRIES, e);
                Thread.sleep(100L << i);
            }
        }
        return new Attempt(Ids.newV7(), new Classification(AttemptOutcome.INTERNAL_ERROR, CircuitSignal.NEUTRAL,
                new Routing.NextTier()), null, describe(last));
    }

    private Attempt tryOnce(DeliveryMessage delivery, Optional<EndpointConfig> found) throws InterruptedException {
        UUID attemptId = Ids.newV7();
        if (found.isEmpty()) {
            return noCall(attemptId, AttemptOutcome.ENDPOINT_DELETED, new Routing.Dead(DeadReason.ENDPOINT_DELETED));
        }
        EndpointConfig endpoint = found.get();
        if (!endpoint.active()) {
            return noCall(attemptId, AttemptOutcome.ENDPOINT_DISABLED, new Routing.Dead(DeadReason.ENDPOINT_DISABLED));
        }
        while (true) {
            Decision decision = acquire(endpoint, attemptId);
            meters.counter("hookline.delivery.gate.decisions", "decision", decision.kind().name()).increment();
            switch (decision.kind()) {
                case OPEN -> {
                    // Q2: a skipped try uses up its tier; the endpoint is down for that time.
                    return noCall(attemptId, AttemptOutcome.SKIPPED_CIRCUIT_OPEN, new Routing.NextTier());
                }
                case DEFER -> {
                    return null;
                }
                case WAIT -> {
                    if (decision.millis() > maxGateWait.toMillis()) {
                        return null;
                    }
                    Thread.sleep(Math.max(1, decision.millis())); // cheap on a virtual thread
                }
                case OK, PROBE -> {
                    return call(delivery, endpoint, attemptId);
                }
            }
        }
    }

    /**
     * The POST itself, between the gate and the result script. If a bug throws in here, the result script is
     * skipped on purpose: the lease expires by itself (20 s), and a probe that never reports is replaced after
     * its timeout. Reporting a made-up outcome could close a circuit that should stay open.
     */
    private Attempt call(DeliveryMessage delivery, EndpointConfig endpoint, UUID attemptId) {
        byte[] body = WebhookRequest.body(delivery);
        Map<String, String> headers = WebhookRequest.headers(delivery, endpoint.secret(), body, clock.instant());
        HttpResult result = http.post(endpoint.url(), headers, body);
        httpLatency.record(Duration.ofMillis(result.latencyMs()));
        Classification classification = classifier.classify(result, clock.instant());
        release(endpoint, attemptId, classification.circuit());
        return new Attempt(attemptId, classification, result, null);
    }

    /**
     * Fail closed (05 §1.2): no Redis, no call. Waits with backoff, 100 ms up to 2 s, until Redis is back. Only
     * "can't reach Redis" is waited out; any other error (e.g. a script bug) is a bug and goes the in-place-retry
     * way.
     */
    private Decision acquire(EndpointConfig endpoint, UUID attemptId) throws InterruptedException {
        long backoffMs = 100;
        while (true) {
            try {
                return gate.acquire(endpoint.id(), endpoint.rateLimitPerSec(), attemptId);
            } catch (RedisConnectionFailureException | QueryTimeoutException e) {
                gateErrors.increment();
                log.warn("Gate for endpoint {} failed, retrying in {} ms: {}", endpoint.id(), backoffMs,
                        e.getMessage());
                Thread.sleep(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 2_000);
            }
        }
    }

    /** Errors are ignored (05 §1.2): the lease expires on its own, and one missed circuit update is harmless. */
    private void release(EndpointConfig endpoint, UUID attemptId, CircuitSignal signal) {
        try {
            Gate.CircuitChange change = gate.release(endpoint.id(), attemptId, signal);
            if (change != Gate.CircuitChange.NONE) {
                meters.counter("hookline.circuit.transitions", "to",
                        change == Gate.CircuitChange.OPENED ? "open" : "closed").increment();
                log.info("Circuit {} for endpoint {}", change == Gate.CircuitChange.OPENED ? "opened" : "closed",
                        endpoint.id());
            }
        } catch (DataAccessException e) {
            gateErrors.increment();
            log.warn("Result script for endpoint {} failed (ignored): {}", endpoint.id(), e.getMessage());
        }
    }

    private static Attempt noCall(UUID attemptId, AttemptOutcome outcome, Routing routing) {
        return new Attempt(attemptId, new Classification(outcome, CircuitSignal.NONE, routing), null, null);
    }

    private static AttemptMessage toMessage(DeliveryMessage delivery, Attempt attempt, Instant startedAt,
                                            Route route) {
        HttpResult http = attempt.http;
        String error = attempt.internalError != null ? attempt.internalError
                : http != null && http.failure() != null ? describe(http.failure()) : null;
        return new AttemptMessage(Messages.VERSION, attempt.attemptId, delivery.deliveryId(), delivery.eventId(),
                delivery.tenantId(), delivery.appId(), delivery.endpointId(), delivery.eventCreatedAt(),
                delivery.replayNo(), delivery.attemptNo(), attempt.classification.outcome(),
                http == null ? null : http.statusCode(),
                http == null ? null : http.latencyMs(),
                error,
                http == null ? null : snippet(http.bodyPrefix()),
                startedAt, route.status(), route.nextAttemptAt(), route.deadReason());
    }

    /** First 256 bytes as text. NUL is removed: Postgres rejects it in text columns, which would stall history. */
    static String snippet(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        return clean(new String(Arrays.copyOf(body, Math.min(body.length, SNIPPET_BYTES)), StandardCharsets.UTF_8));
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return null;
        }
        String text = error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage());
        return clean(text.length() > MAX_ERROR_CHARS ? text.substring(0, MAX_ERROR_CHARS) : text);
    }

    private static String clean(String text) {
        return text.replace("\u0000", "");
    }

    @FunctionalInterface
    private interface Step {
        void run();
    }

    /** Retries an infrastructure step (Postgres or Kafka briefly down) with backoff until it works or we stop. */
    private static void untilSucceeds(String what, Step step) throws InterruptedException {
        long backoffMs = 200;
        while (true) {
            try {
                step.run();
                return;
            } catch (DataAccessException | IllegalStateException e) {
                log.warn("{} failed, retrying in {} ms: {}", what, backoffMs, e.getMessage());
                Thread.sleep(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 10_000);
            }
        }
    }
}
