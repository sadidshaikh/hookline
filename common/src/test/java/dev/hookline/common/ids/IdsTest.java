package dev.hookline.common.ids;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IdsTest {

    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Test
    void v5MatchesRfcExampleFromPythonStdlib() {
        // uuid.uuid5(uuid.NAMESPACE_DNS, "python.org") in Python's standard library.
        UUID dnsNamespace = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8");
        assertThat(Ids.v5(dnsNamespace, "python.org".getBytes()))
                .isEqualTo(UUID.fromString("886313e1-3b8a-5372-9b90-0c9aee199e5d"));
    }

    @Test
    void derivedIdsAreStableAcrossReleases() {
        // Pinned values (computed independently in Python). If these change, every stored derived id breaks:
        // retries and replays would create new deliveries and new webhook-ids.
        assertThat(Ids.eventIdForKey(A, B, "order-42"))
                .isEqualTo(UUID.fromString("20cfa934-8c3d-5612-abe4-888d865d6ddf"));
        assertThat(Ids.deliveryId(A, B))
                .isEqualTo(UUID.fromString("f7f8511e-af54-5b39-ab1f-4c72648d04e4"));
    }

    @Test
    void derivedIdsAreVersion5() {
        UUID id = Ids.deliveryId(A, B);
        assertThat(id.version()).isEqualTo(5);
        assertThat(id.variant()).isEqualTo(2);
    }

    @Test
    void deliveryIdIsDeterministicAndOrderSensitive() {
        assertThat(Ids.deliveryId(A, B)).isEqualTo(Ids.deliveryId(A, B));
        assertThat(Ids.deliveryId(A, B)).isNotEqualTo(Ids.deliveryId(B, A));
    }

    @Test
    void eventIdDependsOnEveryInput() {
        UUID base = Ids.eventIdForKey(A, B, "order-42");
        assertThat(Ids.eventIdForKey(A, B, "order-42")).isEqualTo(base);
        assertThat(Ids.eventIdForKey(A, B, "order-43")).isNotEqualTo(base);
        assertThat(Ids.eventIdForKey(B, B, "order-42")).isNotEqualTo(base);
        assertThat(Ids.eventIdForKey(A, A, "order-42")).isNotEqualTo(base);
    }

    @Test
    void sameKeyInAnotherAppGivesAnotherEventId() {
        // Tenants choose their own keys, so "order-42" in two apps must not collide.
        UUID app1 = UUID.randomUUID();
        UUID app2 = UUID.randomUUID();
        assertThat(Ids.eventIdForKey(A, app1, "order-42")).isNotEqualTo(Ids.eventIdForKey(A, app2, "order-42"));
    }

    @Test
    void eventAndDeliveryNamespacesNeverCollide() {
        // Same 32 input bytes, different kind of id: the namespaces keep them apart.
        assertThat(Ids.eventIdForKey(A, B, "")).isNotEqualTo(Ids.deliveryId(A, B));
    }

    @Test
    void v7HasVersionVariantAndEmbeddedTime() {
        long before = System.currentTimeMillis();
        UUID id = Ids.newV7();
        long after = System.currentTimeMillis();

        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
        long embeddedMillis = id.getMostSignificantBits() >>> 16;
        assertThat(embeddedMillis).isBetween(before, after);
    }

    @Test
    void v7SortsByTime() {
        UUID earlier = Ids.v7(1_766_224_830_000L);
        UUID later = Ids.v7(1_766_224_830_001L);
        // Postgres compares uuids as unsigned bytes; the string form sorts the same way.
        assertThat(earlier.toString()).isLessThan(later.toString());
    }

    @Test
    void v7IsUnique() {
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            ids.add(Ids.newV7());
        }
        assertThat(ids).hasSize(100_000);
    }
}
