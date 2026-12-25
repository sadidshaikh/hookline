package dev.hookline.worker.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("hookline")
public record WorkerProperties(Worker worker, Cache cache) {

    /**
     * @param instanceId unique per running process; prefixes Kafka transactional ids, so two instances never fence
     *                   each other's transactions
     */
    public record Worker(String instanceId, Fanout fanout, History history) {
    }

    public record Fanout(@DefaultValue("3") int concurrency) {
    }

    public record History(@DefaultValue("3") int concurrency, @DefaultValue("500") int maxBatch) {
    }

    public record Cache(@DefaultValue("30s") Duration endpointRefresh) {
    }
}
