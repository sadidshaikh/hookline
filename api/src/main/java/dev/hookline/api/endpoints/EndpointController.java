package dev.hookline.api.endpoints;

import dev.hookline.api.auth.CurrentTenant;
import dev.hookline.api.auth.Tenant;
import dev.hookline.api.web.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EndpointController {

    private final EndpointService endpoints;

    public EndpointController(EndpointService endpoints) {
        this.endpoints = endpoints;
    }

    @PostMapping("/v1/apps/{appUid}/endpoints")
    ResponseEntity<CreatedEndpointView> create(@CurrentTenant Tenant tenant, @PathVariable String appUid,
                                               @Valid @RequestBody CreateEndpointRequest request) {
        CreatedEndpointView created = endpoints.create(tenant, appUid, request);
        return ResponseEntity.created(URI.create("/v1/endpoints/" + created.id())).body(created);
    }

    @GetMapping("/v1/apps/{appUid}/endpoints")
    Page<EndpointView> list(@CurrentTenant Tenant tenant, @PathVariable String appUid,
                            @RequestParam(required = false) String cursor,
                            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return endpoints.list(tenant, appUid, cursor, limit);
    }

    @GetMapping("/v1/endpoints/{endpointId}")
    EndpointView get(@CurrentTenant Tenant tenant, @PathVariable UUID endpointId) {
        return endpoints.get(tenant, endpointId);
    }

    @PatchMapping("/v1/endpoints/{endpointId}")
    EndpointView update(@CurrentTenant Tenant tenant, @PathVariable UUID endpointId,
                        @Valid @RequestBody UpdateEndpointRequest request) {
        return endpoints.update(tenant, endpointId, request);
    }

    @DeleteMapping("/v1/endpoints/{endpointId}")
    ResponseEntity<Void> delete(@CurrentTenant Tenant tenant, @PathVariable UUID endpointId) {
        endpoints.delete(tenant, endpointId);
        return ResponseEntity.noContent().build();
    }
}
