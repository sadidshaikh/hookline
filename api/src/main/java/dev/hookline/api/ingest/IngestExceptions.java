package dev.hookline.api.ingest;

/** Ingest outcomes that are not 202/200. {@code ApiExceptionHandler} turns each into its problem response. */
public final class IngestExceptions {

    private IngestExceptions() {
    }

    /** 413: the body is over the limit. */
    public static class PayloadTooLarge extends RuntimeException {
        public PayloadTooLarge(int limit) {
            super("The request body must be at most " + limit + " bytes");
        }
    }

    /** 400: the body is not a valid event. */
    public static class InvalidEvent extends RuntimeException {
        private final String field;

        public InvalidEvent(String field, String message) {
            super(message);
            this.field = field;
        }

        public String field() {
            return field;
        }
    }

    /** 409: another request with this idempotency key is still being processed. */
    public static class IdempotencyInProgress extends RuntimeException {
        public IdempotencyInProgress() {
            super("A request with this idempotency key is still in progress; retry shortly");
        }
    }

    /** 422: the idempotency key was already used with a different body. */
    public static class IdempotencyMismatch extends RuntimeException {
        public IdempotencyMismatch() {
            super("This idempotency key was already used with a different request body");
        }
    }

    /** 503: Kafka did not confirm the write. Nothing was accepted. */
    public static class PublishFailed extends RuntimeException {
        public PublishFailed(Throwable cause) {
            super("The event could not be stored; nothing was accepted. Retry.", cause);
        }
    }
}
