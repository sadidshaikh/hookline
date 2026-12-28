package dev.hookline.worker.fanout;

import dev.hookline.common.ids.Ids;
import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.messages.EventMessage;
import dev.hookline.common.messages.MalformedMessageException;
import dev.hookline.common.messages.MessageCodec;
import dev.hookline.common.messages.Messages;
import dev.hookline.common.topics.Topics;
import dev.hookline.worker.kafka.PoisonPublisher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Turns each event into one delivery per matching endpoint (docs/04-low-level-design.md §3, ADR-007).
 *
 * <p>Runs inside a Kafka transaction started by the container ({@code fanoutContainerFactory}): every delivery sent
 * here, plus the offsets of this batch of events, are committed together when the method returns. If anything
 * throws, the transaction aborts: the deliveries already sent stay invisible to {@code read_committed} readers,
 * the offsets are not committed, and the whole batch runs again. That is what makes a crash in the middle of a
 * batch produce <i>no</i> duplicate deliveries.
 *
 * <p>The deliveryId is derived from (eventId, endpointId), so even a re-run outside this guarantee (e.g. a replayed
 * event) would carry the same webhook-id.
 */
@Component
public class FanoutListener {

    private final EndpointCache endpoints;
    private final KafkaTemplate<String, byte[]> kafka;
    private final MessageCodec codec;
    private final PoisonPublisher poison;
    private final Counter deliveriesCreated;
    private final Counter eventsWithoutTargets;

    public FanoutListener(EndpointCache endpoints, @Qualifier("fanoutTemplate") KafkaTemplate<String, byte[]> kafka,
                          MessageCodec codec, PoisonPublisher poison, MeterRegistry meters) {
        this.endpoints = endpoints;
        this.kafka = kafka;
        this.codec = codec;
        this.poison = poison;
        this.deliveriesCreated = Counter.builder("hookline.fanout.deliveries")
                .description("Deliveries created by fan-out").register(meters);
        this.eventsWithoutTargets = Counter.builder("hookline.fanout.events.unmatched")
                .description("Events that matched no active endpoint").register(meters);
    }

    @KafkaListener(id = "fanout", topics = Topics.EVENTS, groupId = "fanout",
            containerFactory = "fanoutContainerFactory")
    public void onEvents(List<ConsumerRecord<String, byte[]>> records) {
        int created = 0;
        for (ConsumerRecord<String, byte[]> record : records) {
            EventMessage event;
            try {
                event = codec.fromBytes(record.value(), EventMessage.class);
            } catch (MalformedMessageException e) {
                poison.publish(record, e);
                continue;
            }
            MDC.put("eventId", event.eventId().toString()); // log lines about this event carry its id
            try {
                created += fanOut(event);
            } finally {
                MDC.remove("eventId");
            }
        }
        // Counted after the loop; if the transaction aborts later these are slightly high for that batch.
        deliveriesCreated.increment(created);
    }

    private int fanOut(EventMessage event) {
        int matched = 0;
        for (FanoutTarget target : endpoints.activeEndpoints(event.appId())) {
            if (!target.accepts(event.eventType())) {
                continue;
            }
            DeliveryMessage delivery = new DeliveryMessage(Messages.VERSION,
                    Ids.deliveryId(event.eventId(), target.endpointId()),
                    event.eventId(), event.tenantId(), event.appId(), target.endpointId(),
                    event.eventType(), event.payload(), event.createdAt(),
                    0,      // replayNo: original delivery
                    1,      // attemptNo: the first try
                    0,      // tier 0: no retry budget used yet
                    null,   // dueAt: due now
                    null);
            // Keyed by endpointId: all deliveries to one endpoint share a partition (ordering, and one worker
            // applies that endpoint's rate limit and circuit at a time).
            kafka.send(Topics.DELIVERIES, target.endpointId().toString(), codec.toBytes(delivery));
            matched++;
        }
        if (matched == 0) {
            eventsWithoutTargets.increment();
        }
        return matched;
    }
}
