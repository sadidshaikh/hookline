package dev.hookline.worker.config;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("hookline")
public record WorkerProperties(Worker worker, Cache cache, Ssrf ssrf) {

    /**
     * @param instanceId unique per running process; prefixes Kafka transactional ids, so two instances never fence
     *                   each other's transactions
     */
    public record Worker(String instanceId, Fanout fanout, History history, Delivery delivery) {
    }

    public record Fanout(@DefaultValue("3") int concurrency) {
    }

    public record History(@DefaultValue("3") int concurrency, @DefaultValue("500") int maxBatch) {
    }

    /**
     * Delivery engine (docs/04-low-level-design.md §4, §8).
     *
     * @param consumers     consumer loops per instance, one platform thread each
     * @param window        records per partition polled but not committable before the partition is paused
     * @param shutdownGrace how long revoke and shutdown wait for in-flight records
     */
    public record Delivery(
            @DefaultValue("4") int consumers,
            @DefaultValue("500") int maxPollRecords,
            @DefaultValue("1000") int window,
            @DefaultValue("1s") Duration commitInterval,
            @DefaultValue("20s") Duration shutdownGrace,
            @DefaultValue("5s") Duration connectTimeout,
            @DefaultValue("15s") Duration totalTimeout,
            @DefaultValue("25") int maxConnectionsPerRoute,
            @DefaultValue("10000") int maxConnectionsTotal) {
    }

    public record Cache(@DefaultValue("30s") Duration endpointRefresh) {
    }

    /** @param allowedHosts hosts that skip the SSRF address check; empty in production (04-LLD §4.8) */
    public record Ssrf(@DefaultValue Set<String> allowedHosts) {
    }
}
