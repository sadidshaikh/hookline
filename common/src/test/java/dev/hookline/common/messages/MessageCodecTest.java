package dev.hookline.common.messages;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.hookline.common.ids.Ids;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class MessageCodecTest {

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID APP = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID ENDPOINT = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID EVENT = UUID.fromString("01a29753-0e06-7755-9259-9d2bb1b3f24d");
    private static final Instant CREATED = Instant.parse("2026-12-20T10:00:00.123Z");

    private final MessageCodec codec = new MessageCodec();
    private final JsonNode payload = codec.mapper().readTree("{\"paymentId\":\"pay_123\",\"amount\":2000}");

    private DeliveryMessage delivery(Long dueAt, DeadReason deadReason) {
        return new DeliveryMessage(1, Ids.deliveryId(EVENT, ENDPOINT), EVENT, TENANT, APP, ENDPOINT,
                "payment.succeeded", payload, CREATED, 0, 1, 0, dueAt, deadReason);
    }

    private String json(Object message) {
        return new String(codec.toBytes(message), StandardCharsets.UTF_8);
    }

    private DeliveryMessage readDelivery(String json) {
        return codec.fromBytes(json.getBytes(StandardCharsets.UTF_8), DeliveryMessage.class);
    }

    @Test
    void eventRoundTrips() {
        EventMessage event = new EventMessage(1, EVENT, TENANT, APP, "payment.succeeded", payload, "order-42", CREATED);
        assertThat(codec.fromBytes(codec.toBytes(event), EventMessage.class)).isEqualTo(event);
    }

    @Test
    void deliveryRoundTrips() {
        DeliveryMessage message = delivery(1_766_224_830_000L, null);
        assertThat(readDelivery(json(message))).isEqualTo(message);
    }

    @Test
    void attemptRoundTrips() {
        AttemptMessage attempt = new AttemptMessage(1, Ids.newV7(), Ids.deliveryId(EVENT, ENDPOINT), EVENT, TENANT, APP,
                ENDPOINT, CREATED, 0, 2, AttemptOutcome.SERVER_ERROR, 503, 120, null, "Service Unavailable",
                Instant.parse("2026-12-20T10:00:31Z"), DeliveryStatus.RETRYING, Instant.parse("2026-12-20T10:05:31Z"), null);
        assertThat(codec.fromBytes(codec.toBytes(attempt), AttemptMessage.class)).isEqualTo(attempt);
    }

    @Test
    void writesTheDocumentedWireFormat() {
        String json = json(delivery(null, DeadReason.SSRF_BLOCKED));

        assertThat(json)
                .startsWith("{\"v\":1,")
                .contains("\"payload\":{\"paymentId\":\"pay_123\",\"amount\":2000}")   // nested object, not a string
                .contains("\"eventCreatedAt\":\"2026-12-20T10:00:00.123Z\"")          // ISO-8601
                .contains("\"deadReason\":\"ssrf_blocked\"")                          // lower case, as in Postgres
                .contains("\"dueAt\":null");
    }

    @Test
    void writesStatusEnumsInLowerCase() {
        AttemptMessage attempt = new AttemptMessage(1, Ids.newV7(), Ids.deliveryId(EVENT, ENDPOINT), EVENT, TENANT, APP,
                ENDPOINT, CREATED, 0, 6, AttemptOutcome.SERVER_ERROR, 500, 80, null, null, CREATED,
                DeliveryStatus.DEAD, null, DeadReason.EXHAUSTED);

        assertThat(json(attempt))
                .contains("\"outcome\":\"SERVER_ERROR\"")
                .contains("\"deliveryStatus\":\"dead\"")
                .contains("\"deadReason\":\"exhausted\"");
    }

    @Test
    void ignoresUnknownFields() {
        DeliveryMessage message = delivery(null, null);
        String withExtra = json(message).replace("{\"v\":1,", "{\"v\":1,\"addedLater\":7,");
        assertThat(readDelivery(withExtra)).isEqualTo(message);
    }

    @Test
    void rejectsUnknownVersion() {
        String v2 = json(delivery(null, null)).replace("\"v\":1", "\"v\":2");
        assertThatThrownBy(() -> readDelivery(v2))
                .isInstanceOf(MalformedMessageException.class)
                .rootCause().isInstanceOf(UnsupportedMessageVersionException.class);
    }

    @Test
    void rejectsMissingPrimitiveInsteadOfDefaultingToZero() {
        String noTier = json(delivery(null, null)).replace("\"tier\":0,", "");
        assertThatThrownBy(() -> readDelivery(noTier)).isInstanceOf(MalformedMessageException.class);
    }

    @Test
    void rejectsMissingRequiredId() {
        String noId = json(delivery(null, null)).replaceFirst("\"deliveryId\":\"[^\"]+\",", "");
        assertThatThrownBy(() -> readDelivery(noId)).isInstanceOf(MalformedMessageException.class);
    }

    @Test
    void rejectsOutOfRangeTier() {
        String tier9 = json(delivery(null, null)).replace("\"tier\":0", "\"tier\":9");
        assertThatThrownBy(() -> readDelivery(tier9)).isInstanceOf(MalformedMessageException.class);
    }

    @Test
    void rejectsGarbage() {
        assertThatThrownBy(() -> readDelivery("not json")).isInstanceOf(MalformedMessageException.class);
        assertThatThrownBy(() -> readDelivery("{\"v\":1} trailing")).isInstanceOf(MalformedMessageException.class);
    }

    @Test
    void constructorRejectsInvalidValues() {
        assertThatThrownBy(() -> new DeliveryMessage(1, null, EVENT, TENANT, APP, ENDPOINT, "t", payload, CREATED, 0, 1, 0, null, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new DeliveryMessage(1, EVENT, EVENT, TENANT, APP, ENDPOINT, "t", payload, CREATED, 0, 0, 0, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage(2, EVENT, EVENT, TENANT, APP, ENDPOINT, "t", payload, CREATED, 0, 1, 0, null, null))
                .isInstanceOf(UnsupportedMessageVersionException.class);
    }
}
