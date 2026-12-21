package dev.hookline.common.signing;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WebhookSignerTest {

    // Test vector from the Standard Webhooks specification.
    static final WebhookSecret SPEC_SECRET = WebhookSecret.parse("whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw");
    static final String SPEC_MSG_ID = "msg_p5jXN8AQM9LWM0D4loKWxJek";
    static final long SPEC_TIMESTAMP = 1614265330L;
    static final byte[] SPEC_BODY = "{\"test\": 2432232314}".getBytes(StandardCharsets.UTF_8);
    static final String SPEC_SIGNATURE = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";

    @Test
    void matchesStandardWebhooksSpecVector() {
        assertThat(WebhookSigner.sign(SPEC_SECRET, SPEC_MSG_ID, SPEC_TIMESTAMP, SPEC_BODY)).isEqualTo(SPEC_SIGNATURE);
    }

    @Test
    void signatureChangesWithEveryInput() {
        String base = WebhookSigner.sign(SPEC_SECRET, SPEC_MSG_ID, SPEC_TIMESTAMP, SPEC_BODY);

        assertThat(WebhookSigner.sign(SPEC_SECRET, "msg_other", SPEC_TIMESTAMP, SPEC_BODY)).isNotEqualTo(base);
        assertThat(WebhookSigner.sign(SPEC_SECRET, SPEC_MSG_ID, SPEC_TIMESTAMP + 1, SPEC_BODY)).isNotEqualTo(base);
        assertThat(WebhookSigner.sign(SPEC_SECRET, SPEC_MSG_ID, SPEC_TIMESTAMP, "{}".getBytes())).isNotEqualTo(base);
        assertThat(WebhookSigner.sign(WebhookSecret.generate(), SPEC_MSG_ID, SPEC_TIMESTAMP, SPEC_BODY)).isNotEqualTo(base);
    }
}
