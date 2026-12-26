package dev.hookline.worker.delivery;

import java.nio.ByteBuffer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * A copy of the message's {@code dueAt} in a Kafka header, so the consumer loop can check due times without parsing
 * JSON on its single thread (04-LLD §4.3). The body's {@code dueAt} stays the record of truth; the header is
 * written next to it by {@link ResultPublisher}.
 */
public final class DueTime {

    public static final String HEADER = "hookline-due-at";

    private DueTime() {
    }

    public static void write(Headers headers, long epochMillis) {
        headers.add(HEADER, ByteBuffer.allocate(Long.BYTES).putLong(epochMillis).array());
    }

    /** @return the due time in epoch millis, or 0 (due now) when there is none, e.g. on {@code hookline.deliveries} */
    public static long of(ConsumerRecord<?, ?> record) {
        Header header = record.headers().lastHeader(HEADER);
        if (header == null || header.value() == null || header.value().length != Long.BYTES) {
            return 0;
        }
        return ByteBuffer.wrap(header.value()).getLong();
    }
}
