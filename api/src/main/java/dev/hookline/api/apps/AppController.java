package dev.hookline.api.apps;

import dev.hookline.api.auth.CurrentTenant;
import dev.hookline.api.auth.Tenant;
import dev.hookline.api.web.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/apps")
public class AppController {

    private final AppService apps;

    public AppController(AppService apps) {
        this.apps = apps;
    }

    @PostMapping
    ResponseEntity<AppView> create(@CurrentTenant Tenant tenant, @Valid @RequestBody CreateAppRequest request) {
        App app = apps.create(tenant, request);
        return ResponseEntity.created(URI.create("/v1/apps/" + app.uid())).body(AppView.of(app));
    }

    @GetMapping
    Page<AppView> list(@CurrentTenant Tenant tenant,
                       @RequestParam(required = false) String cursor,
                       @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return apps.list(tenant, cursor, limit);
    }

    @GetMapping("/{appUid}")
    AppView get(@CurrentTenant Tenant tenant, @PathVariable String appUid) {
        return AppView.of(apps.get(tenant, appUid));
    }
}
