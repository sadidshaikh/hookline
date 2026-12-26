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

    /** Highest retry tier; "next tier" after it means dead ({@code exhausted}). */
    public static final int LAST_TIER = 5;

    private Topics() {
    }

    /** The retry topic for a tier, 1..5 (04-LLD §4.1). */
    public static String retry(int tier) {
        if (tier < 1 || tier > LAST_TIER) {
            throw new IllegalArgumentException("retry tier must be 1.." + LAST_TIER + ": " + tier);
        }
        return "hookline.retry." + tier;
    }
}
