package dev.hookline.common.ssrf;

/** An endpoint URL was refused. The message is safe to show to the tenant. */
public class InvalidEndpointUrlException extends IllegalArgumentException {

    public InvalidEndpointUrlException(String message) {
        super(message);
    }

    public InvalidEndpointUrlException(String message, Throwable cause) {
        super(message, cause);
    }
}
