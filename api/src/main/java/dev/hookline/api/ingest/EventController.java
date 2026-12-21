package dev.hookline.api.ingest;

import dev.hookline.api.auth.CurrentTenant;
import dev.hookline.api.auth.Tenant;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
public class EventController {

    private final IngestService ingest;
    private final IngestProperties properties;
    private final JsonMapper json;
    private final MeterRegistry meters;

    public EventController(IngestService ingest, IngestProperties properties, JsonMapper json, MeterRegistry meters) {
        this.ingest = ingest;
        this.properties = properties;
        this.json = json;
        this.meters = meters;
    }

    /** 202 for a new event, 200 for a repeat of a finished idempotent request. */
    @PostMapping("/v1/apps/{appUid}/events")
    ResponseEntity<Map<String, UUID>> send(@CurrentTenant Tenant tenant, @PathVariable String appUid,
                                           HttpServletRequest http) throws IOException {
        Timer.Sample sample = Timer.start(meters);
        String outcome = "error";
        try {
            byte[] body = readLimited(http, properties.maxPayloadBytes());
            IngestService.Result result = ingest.ingest(tenant, appUid, IngestRequest.parse(body, json));
            outcome = result.duplicate() ? "duplicate" : "accepted";
            return ResponseEntity.status(result.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                    .body(Map.of("eventId", result.eventId()));
        } catch (RuntimeException e) {
            outcome = outcomeOf(e);
            throw e;
        } finally {
            // NFR-2: p99 < 50 ms. Histogram buckets let Prometheus compute percentiles across instances.
            sample.stop(Timer.builder("hookline.ingest.requests")
                    .description("Send-event requests, by outcome")
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .register(meters));
        }
    }

    /**
     * Reads the body but never more than {@code limit + 1} bytes, so an oversized or endless body can't fill memory.
     * Content-Length is checked first to reject big bodies without reading them at all.
     */
    static byte[] readLimited(HttpServletRequest http, int limit) throws IOException {
        if (http.getContentLengthLong() > limit) {
            throw new IngestExceptions.PayloadTooLarge(limit);
        }
        try (InputStream in = http.getInputStream()) {
            byte[] body = in.readNBytes(limit + 1);
            if (body.length > limit) {
                throw new IngestExceptions.PayloadTooLarge(limit);
            }
            return body;
        }
    }

    private static String outcomeOf(RuntimeException e) {
        return switch (e) {
            case IngestExceptions.PayloadTooLarge x -> "too_large";
            case IngestExceptions.InvalidEvent x -> "invalid";
            case IngestExceptions.IdempotencyInProgress x -> "in_progress";
            case IngestExceptions.IdempotencyMismatch x -> "mismatch";
            case IngestExceptions.PublishFailed x -> "unavailable";
            case dev.hookline.api.web.NotFoundException x -> "not_found";
            default -> "error";
        };
    }
}
