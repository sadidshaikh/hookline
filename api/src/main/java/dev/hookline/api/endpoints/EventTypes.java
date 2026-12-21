package dev.hookline.api.endpoints;

import java.util.LinkedHashSet;
import java.util.List;

/** Event-type filter rules, shared by create and update. */
final class EventTypes {

    /** Same rule as event ingest (docs/04-low-level-design.md §2): dot-separated lower-case words. */
    static final String PATTERN = "^[a-z0-9_]+(\\.[a-z0-9_]+)*$";
    static final String MESSAGE = "must be dot-separated lower-case words, e.g. payment.succeeded";
    static final int MAX_COUNT = 50;
    static final int MAX_LENGTH = 100;

    private EventTypes() {
    }

    /** Removes duplicates, keeping the first occurrence's order. {@code null} means all types (empty list). */
    static List<String> normalize(List<String> eventTypes) {
        return eventTypes == null ? List.of() : List.copyOf(new LinkedHashSet<>(eventTypes));
    }
}
