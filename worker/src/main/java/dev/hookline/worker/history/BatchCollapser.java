package dev.hookline.worker.history;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reduces a batch to one change per primary key before writing.
 *
 * <p>Needed because Postgres rejects a multi-row upsert that touches the same row twice ("ON CONFLICT DO UPDATE
 * command cannot affect row a second time"), and the batch rewrite ({@code reWriteBatchedInserts}) turns a JDBC
 * batch into exactly such a statement. Collapsing with the same precedence rule as the database means the result
 * is identical to writing the changes one by one, in any order.
 */
public final class BatchCollapser {

    private BatchCollapser() {
    }

    /** Events never change: the first copy of each id is kept. */
    public static List<EventRow> events(List<EventRow> rows) {
        Map<UUID, EventRow> byId = new LinkedHashMap<>();
        for (EventRow row : rows) {
            byId.putIfAbsent(row.id(), row);
        }
        return new ArrayList<>(byId.values());
    }

    /** Attempts never change: the first copy of each id is kept. */
    public static List<AttemptRow> attempts(List<AttemptRow> rows) {
        Map<UUID, AttemptRow> byId = new LinkedHashMap<>();
        for (AttemptRow row : rows) {
            byId.putIfAbsent(row.id(), row);
        }
        return new ArrayList<>(byId.values());
    }

    /** The highest-precedence change of each delivery is kept; on a tie, the first one. */
    public static List<DeliveryRow> deliveries(List<DeliveryRow> rows) {
        Map<UUID, DeliveryRow> byId = new LinkedHashMap<>();
        for (DeliveryRow row : rows) {
            byId.merge(row.id(), row, (kept, candidate) -> candidate.outranks(kept) ? candidate : kept);
        }
        return new ArrayList<>(byId.values());
    }
}
