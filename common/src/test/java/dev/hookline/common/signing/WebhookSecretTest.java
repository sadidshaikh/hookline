package dev.hookline.common.signing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;

class WebhookSecretTest {

    @Test
    void generatesWhsecPrefixedThirtyTwoRandomBytes() {
        WebhookSecret secret = WebhookSecret.generate();

        assertThat(secret.encoded()).startsWith("whsec_");
        assertThat(Base64.getDecoder().decode(secret.encoded().substring("whsec_".length()))).hasSize(32);
        assertThat(WebhookSecret.generate()).isNotEqualTo(secret);
    }

    @Test
    void parsesWhatItEncodes() {
        WebhookSecret secret = WebhookSecret.generate();
        assertThat(WebhookSecret.parse(secret.encoded())).isEqualTo(secret);
    }

    @Test
    void prefixIsOptional() {
        assertThat(WebhookSecret.parse("MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"))
                .isEqualTo(WebhookSecret.parse("whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"));
    }

    @Test
    void rejectsInvalidBase64AndEmptyKeys() {
        assertThatThrownBy(() -> WebhookSecret.parse("whsec_not base64!")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookSecret.parse("whsec_")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toStringNeverRevealsTheSecret() {
        WebhookSecret secret = WebhookSecret.parse("whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw");
        assertThat(secret.toString()).doesNotContain("MfKQ9r8").isEqualTo("WebhookSecret[redacted]");
    }

    @Test
    void keyReturnsACopy() {
        WebhookSecret secret = WebhookSecret.generate();
        secret.key()[0] ^= 1;
        assertThat(WebhookSecret.parse(secret.encoded())).isEqualTo(secret);
    }
}
