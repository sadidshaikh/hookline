package dev.hookline.common.signing;

import static dev.hookline.common.signing.WebhookSignerTest.SPEC_BODY;
import static dev.hookline.common.signing.WebhookSignerTest.SPEC_MSG_ID;
import static dev.hookline.common.signing.WebhookSignerTest.SPEC_SECRET;
import static dev.hookline.common.signing.WebhookSignerTest.SPEC_SIGNATURE;
import static dev.hookline.common.signing.WebhookSignerTest.SPEC_TIMESTAMP;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookVerifierTest {

    private static final String TS = Long.toString(SPEC_TIMESTAMP);

    private static WebhookVerifier verifierAt(long epochSeconds) {
        return new WebhookVerifier(Clock.fixed(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC), Duration.ofMinutes(5));
    }

    private final WebhookVerifier verifier = verifierAt(SPEC_TIMESTAMP + 60);

    @Test
    void acceptsValidSignature() {
        assertThatCode(() -> verifier.verify(SPEC_SECRET, SPEC_MSG_ID, TS, SPEC_SIGNATURE, SPEC_BODY))
                .doesNotThrowAnyException();
    }

    @Test
    void acceptsWhenAnyOfSeveralSignaturesMatches() {
        String header = "v2,abc v1,AAAA " + SPEC_SIGNATURE;
        assertThatCode(() -> verifier.verify(SPEC_SECRET, SPEC_MSG_ID, TS, header, SPEC_BODY))
                .doesNotThrowAnyException();
    }

    @Test
    void acceptsTimestampExactlyAtTheEdgeOfTheWindow() {
        assertThatCode(() -> verifierAt(SPEC_TIMESTAMP + 300).verify(SPEC_SECRET, SPEC_MSG_ID, TS, SPEC_SIGNATURE, SPEC_BODY))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsTamperedBody() {
        byte[] tampered = "{\"test\": 1}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> verifier.verify(SPEC_SECRET, SPEC_MSG_ID, TS, SPEC_SIGNATURE, tampered))
                .isInstanceOf(WebhookVerificationException.class)
                .hasMessageContaining("No matching signature");
    }

    @Test
    void rejectsDifferentMessageId() {
        assertThatThrownBy(() -> verifier.verify(SPEC_SECRET, "msg_other", TS, SPEC_SIGNATURE, SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class);
    }

    @Test
    void rejectsWrongSecret() {
        assertThatThrownBy(() -> verifier.verify(WebhookSecret.generate(), SPEC_MSG_ID, TS, SPEC_SIGNATURE, SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {301, -301, 86_400})
    void rejectsTimestampOutsideTheWindow(long offsetSeconds) {
        WebhookVerifier at = verifierAt(SPEC_TIMESTAMP + offsetSeconds);
        assertThatThrownBy(() -> at.verify(SPEC_SECRET, SPEC_MSG_ID, TS, SPEC_SIGNATURE, SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class)
                .hasMessageContaining("window");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void rejectsMissingTimestamp(String timestamp) {
        assertThatThrownBy(() -> verifier.verify(SPEC_SECRET, SPEC_MSG_ID, timestamp, SPEC_SIGNATURE, SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class);
    }

    @Test
    void rejectsMissingIdOrSignature() {
        assertThatThrownBy(() -> verifier.verify(SPEC_SECRET, null, TS, SPEC_SIGNATURE, SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class);
        assertThatThrownBy(() -> verifier.verify(SPEC_SECRET, SPEC_MSG_ID, TS, "", SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class);
    }

    @Test
    void rejectsNonNumericTimestamp() {
        assertThatThrownBy(() -> verifier.verify(SPEC_SECRET, SPEC_MSG_ID, "yesterday", SPEC_SIGNATURE, SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class)
                .hasMessageContaining("not a number");
    }

    @ParameterizedTest
    @ValueSource(strings = {"v1,!!!notbase64", "g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=", "v2,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE="})
    void rejectsMalformedOrUnknownVersionSignatures(String header) {
        assertThatThrownBy(() -> verifier.verify(SPEC_SECRET, SPEC_MSG_ID, TS, header, SPEC_BODY))
                .isInstanceOf(WebhookVerificationException.class);
    }

    @Test
    void roundTripsWithSigner() {
        WebhookSecret secret = WebhookSecret.generate();
        long now = 1_766_224_830L;
        byte[] body = "{\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
        String signature = WebhookSigner.sign(secret, "f7f8511e-af54-5b39-ab1f-4c72648d04e4", now, body);

        assertThatCode(() -> verifierAt(now).verify(secret, "f7f8511e-af54-5b39-ab1f-4c72648d04e4", Long.toString(now), signature, body))
                .doesNotThrowAnyException();
    }
}
