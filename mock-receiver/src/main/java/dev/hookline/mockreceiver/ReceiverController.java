package dev.hookline.mockreceiver;

import dev.hookline.common.signing.WebhookHeaders;
import dev.hookline.common.signing.WebhookSecret;
import dev.hookline.common.signing.WebhookVerificationException;
import dev.hookline.common.signing.WebhookVerifier;
import java.util.Map;
import java.util.Optional;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * Plays thousands of merchants: the URL path picks the behaviour, {@code n} picks the receiver (and its secret).
 * Every request is signature-checked first, with the same verifier Hookline ships, which proves signing end to end.
 *
 * <p>M5 has {@code /ok/{n}}. The failure modes ({@code /slow}, {@code /flaky}, {@code /down}, {@code /hang},
 * {@code /limit}, {@code /gone}) come in M6.
 */
@RestController
public class ReceiverController {

    private static final Logger log = LoggerFactory.getLogger(ReceiverController.class);

    private final ReceiverLedger ledger;
    private final WebhookVerifier verifier = new WebhookVerifier();

    public ReceiverController(ReceiverLedger ledger) {
        this.ledger = ledger;
    }

    /** Healthy receiver: 200 after 5–20 ms. */
    @PostMapping("/ok/{n}")
    public ResponseEntity<Void> ok(@PathVariable String n,
                                   @RequestHeader(value = WebhookHeaders.ID, required = false) String id,
                                   @RequestHeader(value = WebhookHeaders.TIMESTAMP, required = false) String timestamp,
                                   @RequestHeader(value = WebhookHeaders.SIGNATURE, required = false) String signature,
                                   @RequestBody(required = false) byte[] body) throws InterruptedException {
        if (!verified(n, id, timestamp, signature, body)) {
            return ResponseEntity.status(401).build();
        }
        ledger.recordId(id);
        Thread.sleep(ThreadLocalRandom.current().nextLong(5, 21));
        return ResponseEntity.ok().build();
    }

    private boolean verified(String n, String id, String timestamp, String signature, byte[] body) {
        Optional<WebhookSecret> secret = ledger.secret(n);
        if (secret.isEmpty() || id == null || timestamp == null || signature == null) {
            ledger.count("bad_signature");
            log.warn("Receiver {}: missing secret or webhook headers", n);
            return false;
        }
        try {
            verifier.verify(secret.get(), id, timestamp, signature, body == null ? new byte[0] : body);
            return true;
        } catch (WebhookVerificationException e) {
            ledger.count("bad_signature");
            log.warn("Receiver {}: bad signature on {}: {}", n, id, e.getMessage());
            return false;
        }
    }

    @GetMapping("/stats")
    public Map<String, Long> stats() {
        return ledger.stats();
    }

    @DeleteMapping("/stats")
    public ResponseEntity<Void> reset() {
        ledger.reset();
        return ResponseEntity.noContent().build();
    }
}
