package dev.hookline.api.apps;

import java.time.Instant;

/** An application as the API shows it (schema {@code Application}). Internal ids are not exposed. */
public record AppView(String uid, String name, Instant createdAt) {

    static AppView of(App app) {
        return new AppView(app.uid(), app.name(), app.createdAt());
    }
}
