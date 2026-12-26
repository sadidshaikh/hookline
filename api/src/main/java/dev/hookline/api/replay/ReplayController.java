package dev.hookline.api.replay;

import dev.hookline.api.auth.CurrentTenant;
import dev.hookline.api.auth.Tenant;
import java.time.Instant;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code POST /v1/deliveries/{id}/replay} and {@code POST /v1/endpoints/{id}/replay} (api/openapi.yaml). */
@RestController
public class ReplayController {

    private final ReplayService replays;

    public ReplayController(ReplayService replays) {
        this.replays = replays;
    }

    @PostMapping("/v1/deliveries/{deliveryId}/replay")
    ResponseEntity<ReplayService.Replayed> replayOne(@CurrentTenant Tenant tenant, @PathVariable UUID deliveryId) {
        return ResponseEntity.accepted().body(replays.replayOne(tenant, deliveryId));
    }

    @PostMapping("/v1/endpoints/{endpointId}/replay")
    ResponseEntity<ReplayService.BulkReplayed> replayEndpoint(
            @CurrentTenant Tenant tenant, @PathVariable UUID endpointId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant since,
            @RequestParam(required = false) String cursor) {
        return ResponseEntity.accepted().body(replays.replayEndpoint(tenant, endpointId, since, cursor));
    }
}
