package dev.hookline.mockreceiver;

import dev.hookline.common.signing.WebhookHeaders;
import dev.hookline.common.signing.WebhookSecret;
import dev.hookline.common.signing.WebhookVerificationException;
import dev.hookline.common.signing.WebhookVerifier;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Plays thousands of merchants: the URL path picks the behaviour, {@code n} picks the receiver (and its secret)
 * (docs/06-testing-and-load-testing.md §2).
 *
 * <pre>
 * /ok/{n}               200 after 5–20 ms
 * /slow/{n}?ms=2000     200 after the given delay
 * /flaky/{n}?fail=0.3   500 at the given rate, else 200
 * /down/{n}             always 503
 * /hang/{n}             never answers in time (tests Hookline's 15 s deadline)
 * /limit/{n}?rps=5      429 with Retry-After above the given rate per receiver, else 200
 * /gone/{n}             410
 * </pre>
 *
 * <p>Every request is signature-checked first, with the same verifier Hookline ships (401 on failure). A
 * {@code webhook-id} is recorded only when the answer is 2xx, i.e. when the receiver accepted the webhook: so
 * {@code duplicate} counts re-deliveries of something already accepted, and retries after a 5xx don't count.
 * Each response also bumps a {@code <mode>.<status>} counter, shown by {@code GET /stats}.
 */
@RestController
public class ReceiverController {

    private static final Logger log = LoggerFactory.getLogger(ReceiverController.class);
    private static final Duration HANG = Duration.ofMinutes(10);

    private final ReceiverLedger ledger;
    private final WebhookVerifier verifier = new WebhookVerifier();
    private final JsonMapper json;
    private final MeterRegistry meters;
    /** /limit: receiver → current one-second window. In memory: one mock-receiver instance per test. */
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public ReceiverController(ReceiverLedger ledger, JsonMapper json, MeterRegistry meters) {
        this.ledger = ledger;
        this.json = json;
        this.meters = meters;
    }

    /** The webhook headers and body, as received. */
    record Webhook(String n, String id, String timestamp, String signature, byte[] body) {
    }

    @FunctionalInterface
    private interface Behaviour {
        int respond() throws InterruptedException;
    }

    @PostMapping("/ok/{n}")
    public ResponseEntity<Void> ok(@PathVariable String n,
                                   @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                   @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                   @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                   @RequestBody(required = false) byte[] body) throws InterruptedException {
        return handle("ok", new Webhook(n, id, timestamp, signature, body), () -> {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 21));
            return 200;
        });
    }

    @PostMapping("/slow/{n}")
    public ResponseEntity<Void> slow(@PathVariable String n, @RequestParam(defaultValue = "2000") long ms,
                                     @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                     @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                     @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                     @RequestBody(required = false) byte[] body) throws InterruptedException {
        return handle("slow", new Webhook(n, id, timestamp, signature, body), () -> {
            Thread.sleep(ms);
            return 200;
        });
    }

    @PostMapping("/flaky/{n}")
    public ResponseEntity<Void> flaky(@PathVariable String n, @RequestParam(defaultValue = "0.3") double fail,
                                      @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                      @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                      @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                      @RequestBody(required = false) byte[] body) throws InterruptedException {
        return handle("flaky", new Webhook(n, id, timestamp, signature, body),
                () -> ThreadLocalRandom.current().nextDouble() < fail ? 500 : 200);
    }

    @PostMapping("/down/{n}")
    public ResponseEntity<Void> down(@PathVariable String n,
                                     @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                     @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                     @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                     @RequestBody(required = false) byte[] body) throws InterruptedException {
        return handle("down", new Webhook(n, id, timestamp, signature, body), () -> 503);
    }

    /** Holds the request far past Hookline's 15 s deadline. Cheap: a sleeping virtual thread. */
    @PostMapping("/hang/{n}")
    public ResponseEntity<Void> hang(@PathVariable String n,
                                     @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                     @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                     @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                     @RequestBody(required = false) byte[] body) throws InterruptedException {
        return handle("hang", new Webhook(n, id, timestamp, signature, body), () -> {
            Thread.sleep(HANG);
            return 503;
        });
    }

    @PostMapping("/limit/{n}")
    public ResponseEntity<Void> limit(@PathVariable String n, @RequestParam(defaultValue = "5") int rps,
                                      @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                      @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                      @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                      @RequestBody(required = false) byte[] body) throws InterruptedException {
        Webhook webhook = new Webhook(n, id, timestamp, signature, body);
        if (!verified(webhook)) {
            return ResponseEntity.status(401).build();
        }
        if (!allow(n, rps)) {
            ledger.count("limit.429");
            return ResponseEntity.status(429).header("Retry-After", "1").build();
        }
        return respond("limit", webhook, 200);
    }

    @PostMapping("/gone/{n}")
    public ResponseEntity<Void> gone(@PathVariable String n,
                                     @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                     @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                     @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                     @RequestBody(required = false) byte[] body) throws InterruptedException {
        return handle("gone", new Webhook(n, id, timestamp, signature, body), () -> 410);
    }

    private ResponseEntity<Void> handle(String mode, Webhook webhook, Behaviour behaviour)
            throws InterruptedException {
        if (!verified(webhook)) {
            return ResponseEntity.status(401).build();
        }
        return respond(mode, webhook, behaviour.respond());
    }

    private ResponseEntity<Void> respond(String mode, Webhook webhook, int status) {
        if (status >= 200 && status < 300 && ledger.recordId(webhook.id())) {
            recordLatency(mode, webhook);
        }
        ledger.count(mode + "." + status);
        return ResponseEntity.status(status).build();
    }

    /**
     * End-to-end latency as a merchant sees it (06 §2, item 3): now minus the event's {@code timestamp} in the body,
     * which is when Hookline accepted the event. Recorded once per webhook, when it is first accepted, so a flaky
     * mode's latency includes its retries. Comparing {@code mode="ok"} between runs with and without broken
     * endpoints is how NFR-4 (isolation) is measured. Across machines this needs synced clocks (NTP).
     */
    private void recordLatency(String mode, Webhook webhook) {
        try {
            JsonNode timestamp = json.readTree(webhook.body()).get("timestamp");
            if (timestamp != null) {
                Duration latency = Duration.between(Instant.parse(timestamp.asString()), Instant.now());
                Timer.builder("mockreceiver.e2e.latency")
                        .description("Event accepted by Hookline → first accepted here, per receiver mode")
                        .tag("mode", mode).publishPercentileHistogram().register(meters)
                        .record(latency.isNegative() ? Duration.ZERO : latency);
            }
        } catch (RuntimeException e) {
            log.warn("Receiver {}: no readable timestamp in webhook {}: {}", webhook.n(), webhook.id(), e.getMessage());
        }
    }

    private boolean verified(Webhook webhook) {
        Optional<WebhookSecret> secret = ledger.secret(webhook.n());
        if (secret.isEmpty() || webhook.id() == null || webhook.timestamp() == null || webhook.signature() == null) {
            ledger.count("bad_signature");
            log.warn("Receiver {}: missing secret or webhook headers", webhook.n());
            return false;
        }
        try {
            verifier.verify(secret.get(), webhook.id(), webhook.timestamp(), webhook.signature(),
                    webhook.body() == null ? new byte[0] : webhook.body());
            return true;
        } catch (WebhookVerificationException e) {
            ledger.count("bad_signature");
            log.warn("Receiver {}: bad signature on {}: {}", webhook.n(), webhook.id(), e.getMessage());
            return false;
        }
    }

    /** Fixed one-second windows: at most {@code rps} accepted per receiver per wall-clock second. */
    private boolean allow(String n, int rps) {
        long second = System.currentTimeMillis() / 1000;
        Window window = windows.compute(n, (key, current) ->
                current == null || current.second != second ? new Window(second, 1) : current.next());
        return window.count <= rps;
    }

    private record Window(long second, int count) {
        Window next() {
            return new Window(second, count + 1);
        }
    }

    @GetMapping("/stats")
    public Map<String, Long> stats() {
        return ledger.stats();
    }

    @DeleteMapping("/stats")
    public ResponseEntity<Void> reset() {
        ledger.reset();
        windows.clear();
        return ResponseEntity.noContent().build();
    }
}
