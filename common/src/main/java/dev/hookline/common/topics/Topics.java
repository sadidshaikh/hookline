package dev.hookline.common.topics;

/** Kafka topic names. Partition counts and settings live in deploy/compose/kafka/create-topics.sh. */
public final class Topics {

    public static final String EVENTS = "hookline.events";
    public static final String DELIVERIES = "hookline.deliveries";
    public static final String RETRY_1 = "hookline.retry.1";
    public static final String RETRY_2 = "hookline.retry.2";
    public static final String RETRY_3 = "hookline.retry.3";
    public static final String RETRY_4 = "hookline.retry.4";
    public static final String RETRY_5 = "hookline.retry.5";
    public static final String DEFERRED = "hookline.deferred";
    public static final String DLQ = "hookline.dlq";
    public static final String ATTEMPTS = "hookline.attempts";
    public static final String POISON = "hookline.poison";

    private Topics() {
    }
}
