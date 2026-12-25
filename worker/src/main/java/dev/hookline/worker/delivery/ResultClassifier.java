package dev.hookline.worker.delivery;

import dev.hookline.common.messages.AttemptOutcome;
import dev.hookline.common.messages.DeadReason;
import dev.hookline.common.ssrf.BlockedAddressException;
import dev.hookline.worker.delivery.Classification.CircuitSignal;
import dev.hookline.worker.delivery.Classification.Routing;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * Maps the result of a POST to an outcome, a circuit signal and a routing decision: the table in
 * docs/04-low-level-design.md §4.6, row by row. A pure function, so every row is easy to test.
 *
 * <p>4xx (other than 410 and 429) doesn't count against the circuit: the receiver is up and answering, so it is a
 * configuration problem, not an outage.
 */
public final class ResultClassifier {

    private static final Routing DONE = new Routing.Done();
    private static final Routing NEXT_TIER = new Routing.NextTier();

    public Classification classify(HttpResult result, Instant now) {
        if (result.statusCode() == null) {
            return classifyFailure(result);
        }
        int code = result.statusCode();
        if (code >= 200 && code < 300) {
            return new Classification(AttemptOutcome.SUCCEEDED, CircuitSignal.SUCCESS, DONE);
        }
        if (code == 410) {
            return new Classification(AttemptOutcome.GONE, CircuitSignal.NEUTRAL, new Routing.Dead(DeadReason.GONE));
        }
        if (code == 429) {
            return new Classification(AttemptOutcome.RATE_LIMITED, CircuitSignal.NEUTRAL,
                    new Routing.RetryAfter(parseRetryAfter(result.retryAfter(), now)));
        }
        if (code >= 500) {
            return new Classification(AttemptOutcome.SERVER_ERROR, CircuitSignal.FAILURE, NEXT_TIER);
        }
        // 1xx (shouldn't reach here), 3xx (redirects are not followed) and other 4xx.
        return new Classification(AttemptOutcome.CLIENT_ERROR, CircuitSignal.NEUTRAL, NEXT_TIER);
    }

    private static Classification classifyFailure(HttpResult result) {
        if (causedBy(result.failure(), BlockedAddressException.class)) {
            return new Classification(AttemptOutcome.BLOCKED, CircuitSignal.NEUTRAL,
                    new Routing.Dead(DeadReason.SSRF_BLOCKED));
        }
        // InterruptedIOException covers SocketTimeoutException and HttpClient's ConnectTimeoutException.
        if (result.deadlineHit() || causedBy(result.failure(), InterruptedIOException.class)) {
            return new Classification(AttemptOutcome.TIMEOUT, CircuitSignal.FAILURE, NEXT_TIER);
        }
        // Connection refused or reset, TLS failure, no response, DNS name not found.
        return new Classification(AttemptOutcome.NETWORK_ERROR, CircuitSignal.FAILURE, NEXT_TIER);
    }

    /** {@code Retry-After} is either seconds or an HTTP date (RFC 9110 §10.2.3). */
    static Duration parseRetryAfter(String value, Instant now) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        try {
            long seconds = Long.parseLong(trimmed);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException notSeconds) {
            try {
                Instant at = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration wait = Duration.between(now, at);
                return wait.isNegative() ? Duration.ZERO : wait;
            } catch (DateTimeParseException unreadable) {
                return null;
            }
        }
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
