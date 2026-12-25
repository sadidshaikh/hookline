package dev.hookline.worker.delivery;

import dev.hookline.common.ids.Ids;
import dev.hookline.common.messages.AttemptMessage;
import dev.hookline.common.messages.AttemptOutcome;
import dev.hookline.common.messages.DeadReason;
import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.DeliveryStatus;
import dev.hookline.common.messages.MalformedMessageException;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.messages.Messages;
import dev.hookline.worker.delivery.Classification.CircuitSignal;
import dev.hookline.worker.delivery.Classification.Routing;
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
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Handles one record of the delivery topics, start to finish (docs/04-low-level-design.md §4.4), on its own virtual
 * thread. It returns only when the record is fully handled, i.e. its results are confirmed by Kafka; only then does
 * the consumer loop mark the offset done. It throws only when the worker is stopping, which leaves the record for
 * the next owner.
 *
 * <p>Steps: parse → look up the endpoint → sign and POST → classify → publish the {@link AttemptMessage}.
 *
 * <p>Still to come in M6: the gate (circuit breaker, in-flight cap, rate limit) before the POST, and the
 * {@code Router}, which publishes the retry / DLQ message. Until then a failed try is recorded (status
 * {@code retrying}) but not retried.
 */
@Component
public class DeliveryProcessor {

    private static final Logger log = LoggerFactory.getLogger(DeliveryProcessor.class);
    private static final int IN_PLACE_RETRIES = 3;
    private static final int SNIPPET_BYTES = 256;
    private static final int MAX_ERROR_CHARS = 500;
    private static final int LAST_TIER = 5;

    private final MessageCodec codec;
    private final EndpointLookup endpoints;
    private final WebhookHttpClient http;
    private final ResultClassifier classifier;
    private final ResultPublisher results;
    private final PoisonPublisher poison;
    private final Clock clock;
    private final Map<AttemptOutcome, Counter> attemptsByOutcome = new EnumMap<>(AttemptOutcome.class);
    private final Timer httpLatency;

    public DeliveryProcessor(MessageCodec codec, EndpointLookup endpoints, WebhookHttpClient http,
                             ResultClassifier classifier, ResultPublisher results, PoisonPublisher poison,
                             Clock clock, MeterRegistry meters) {
        this.codec = codec;
        this.endpoints = endpoints;
        this.http = http;
        this.classifier = classifier;
        this.results = results;
        this.poison = poison;
        this.clock = clock;
        for (AttemptOutcome outcome : AttemptOutcome.values()) {
            attemptsByOutcome.put(outcome, Counter.builder("hookline.delivery.attempts")
                    .description("Delivery tries by outcome").tag("outcome", outcome.name()).register(meters));
        }
        this.httpLatency = Timer.builder("hookline.delivery.http")
                .description("Duration of webhook POSTs that got a response or failed on the network")
                .publishPercentileHistogram().register(meters);
    }

    public void process(ConsumerRecord<String, byte[]> record) throws InterruptedException {
        DeliveryMessage delivery;
        try {
            delivery = codec.fromBytes(record.value(), DeliveryMessage.class);
        } catch (MalformedMessageException e) {
            untilSucceeds("poison " + record.topic() + "-" + record.partition() + "@" + record.offset(),
                    () -> poison.publish(record, e));
            return;
        }
        Optional<EndpointConfig> endpoint = lookUp(delivery);
        Instant startedAt = clock.instant();
        Attempt attempt = tryWithInPlaceRetries(delivery, endpoint);
        attemptsByOutcome.get(attempt.classification.outcome()).increment();
        results.publish(toMessage(delivery, attempt, startedAt));
    }

    /** A cache miss while Postgres is down waits and retries; the record is never skipped (05 §1.3). */
    private Optional<EndpointConfig> lookUp(DeliveryMessage delivery) throws InterruptedException {
        AtomicReference<Optional<EndpointConfig>> found = new AtomicReference<>();
        untilSucceeds("endpoint lookup " + delivery.endpointId(), () -> found.set(endpoints.find(delivery.endpointId())));
        return found.get();
    }

    /** What one try produced. {@code http} is null when no call was made. */
    private record Attempt(Classification classification, HttpResult http, String internalError) {
    }

    /**
     * An unexpected exception is a Hookline bug. It is retried in place a few times (it may be transient), then
     * recorded as {@code INTERNAL_ERROR} and routed on, so a bug can neither loop forever nor block the partition
     * (05 §1.4).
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
        return new Attempt(new Classification(AttemptOutcome.INTERNAL_ERROR, CircuitSignal.NEUTRAL,
                new Routing.NextTier()), null, describe(last));
    }

    private Attempt tryOnce(DeliveryMessage delivery, Optional<EndpointConfig> found) {
        if (found.isEmpty()) {
            return noCall(AttemptOutcome.ENDPOINT_DELETED, DeadReason.ENDPOINT_DELETED);
        }
        EndpointConfig endpoint = found.get();
        if (!endpoint.active()) {
            return noCall(AttemptOutcome.ENDPOINT_DISABLED, DeadReason.ENDPOINT_DISABLED);
        }
        byte[] body = WebhookRequest.body(delivery);
        Map<String, String> headers = WebhookRequest.headers(delivery, endpoint.secret(), body, clock.instant());
        HttpResult result = http.post(endpoint.url(), headers, body);
        httpLatency.record(Duration.ofMillis(result.latencyMs()));
        return new Attempt(classifier.classify(result, clock.instant()), result, null);
    }

    private static Attempt noCall(AttemptOutcome outcome, DeadReason reason) {
        return new Attempt(new Classification(outcome, CircuitSignal.NONE, new Routing.Dead(reason)), null, null);
    }

    private AttemptMessage toMessage(DeliveryMessage delivery, Attempt attempt, Instant startedAt) {
        DeliveryStatus status;
        DeadReason deadReason = null;
        switch (attempt.classification.routing()) {
            case Routing.Done done -> status = DeliveryStatus.SUCCEEDED;
            case Routing.Dead dead -> {
                status = DeliveryStatus.DEAD;
                deadReason = dead.reason();
            }
            // M6: the Router decides the next tier and publishes it. Until then the status says what will happen.
            case Routing.NextTier next -> {
                status = delivery.tier() >= LAST_TIER ? DeliveryStatus.DEAD : DeliveryStatus.RETRYING;
                deadReason = delivery.tier() >= LAST_TIER ? DeadReason.EXHAUSTED : null;
            }
            case Routing.RetryAfter later -> status = DeliveryStatus.RETRYING;
        }
        HttpResult http = attempt.http;
        String error = attempt.internalError != null ? attempt.internalError
                : http != null && http.failure() != null ? describe(http.failure()) : null;
        return new AttemptMessage(Messages.VERSION, Ids.newV7(), delivery.deliveryId(), delivery.eventId(),
                delivery.tenantId(), delivery.appId(), delivery.endpointId(), delivery.eventCreatedAt(),
                delivery.replayNo(), delivery.attemptNo(), attempt.classification.outcome(),
                http == null ? null : http.statusCode(),
                http == null ? null : http.latencyMs(),
                error,
                http == null ? null : snippet(http.bodyPrefix()),
                startedAt, status, null, deadReason);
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
