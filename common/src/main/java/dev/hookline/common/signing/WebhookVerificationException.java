package dev.hookline.common.signing;

/** A webhook failed verification. The message says why and never includes secret material. */
public class WebhookVerificationException extends RuntimeException {

    public WebhookVerificationException(String message) {
        super(message);
    }
}
