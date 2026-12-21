package dev.hookline.api.apps;

import dev.hookline.api.auth.Tenant;
import dev.hookline.api.web.ConflictException;
import dev.hookline.api.web.Cursor;
import dev.hookline.api.web.NotFoundException;
import dev.hookline.api.web.Page;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
public class AppService {

    private final AppRepository apps;

    public AppService(AppRepository apps) {
        this.apps = apps;
    }

    public App create(Tenant tenant, CreateAppRequest request) {
        try {
            return apps.create(tenant.id(), request.uid(), request.name().strip());
        } catch (DuplicateKeyException e) {
            // The unique (tenant_id, uid) constraint decides, so two concurrent creates can't both succeed.
            throw new ConflictException("An application with uid '" + request.uid() + "' already exists");
        }
    }

    /**
     * @throws NotFoundException if the tenant has no such app (including when another tenant has one)
     */
    public App get(Tenant tenant, String uid) {
        return apps.find(tenant.id(), uid).orElseThrow(() -> new NotFoundException("Application '" + uid + "'"));
    }

    public Page<AppView> list(Tenant tenant, String cursor, int limit) {
        return Page.of(apps.list(tenant.id(), Cursor.decode(cursor), limit + 1), limit, App::id, AppView::of);
    }
}
