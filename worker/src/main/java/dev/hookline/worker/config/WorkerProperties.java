package dev.hookline.worker.config;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Worker settings; defaults are in docs/04-low-level-design.md §8. */
@ConfigurationProperties("hookline")
public record WorkerProperties(
        Worker worker,
        Cache cache,
        Ssrf ssrf,
        @DefaultValue Retry retry,
        @DefaultValue Deferred deferred,
        @DefaultValue Endpoint endpoint,
        @DefaultValue Circuit circuit) {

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
     * @param maxConnectionsPerRoute HTTP connections to one host:port. As high as the total on purpose (M8): many
     *                      endpoints can share a host, and a lower limit let one hanging endpoint starve the healthy
     *                      ones on that host. The per-endpoint limit is the in-flight lease in Redis (cap 25).
     */
    public record Delivery(
            @DefaultValue("4") int consumers,
            @DefaultValue("500") int maxPollRecords,
            @DefaultValue("1000") int window,
            @DefaultValue("1s") Duration commitInterval,
            @DefaultValue("20s") Duration shutdownGrace,
            @DefaultValue("5s") Duration connectTimeout,
            @DefaultValue("15s") Duration totalTimeout,
            @DefaultValue("10000") int maxConnectionsPerRoute,
            @DefaultValue("10000") int maxConnectionsTotal) {
    }

    /**
     * Retry tiers 1..5 (04-LLD §4.1).
     *
     * @param delays    delay before the try of tier 1, 2, … 5; exactly five
     * @param jitterMax extra random delay added to each due time, as a fraction of the tier's delay (0.10 = up to
     *                  10% later, never earlier)
     */
    public record Retry(
            @DefaultValue({"30s", "5m", "30m", "2h", "5h"}) List<Duration> delays,
            @DefaultValue("0.10") double jitterMax) {

        public Retry {
            if (delays.size() != 5) {
                throw new IllegalArgumentException("hookline.retry.delays needs exactly 5 values, got " + delays);
            }
            if (jitterMax < 0 || jitterMax > 1) {
                throw new IllegalArgumentException("hookline.retry.jitter-max must be 0..1");
            }
        }
    }

    /** {@code hookline.deferred}: where a try waits when the endpoint is busy or out of tokens (04-LLD §4.6 Q3). */
    public record Deferred(@DefaultValue("5s") Duration delay) {
    }

    /**
     * Per-endpoint limits enforced by the gate (04-LLD §4.5). The rate itself is per endpoint, from
     * {@code endpoints.rate_limit_per_sec}.
     *
     * @param inflightCap  calls to one endpoint running at once, across all workers
     * @param burstSeconds bucket size as seconds of the endpoint's rate (2 s of 50/s = a burst of 100)
     * @param leaseTtl     an in-flight lease expires after this, so a crashed worker's slot frees itself; longer
     *                     than the 15 s call deadline
     * @param maxGateWait  a token wait up to this long sleeps in place; a longer one goes to {@code deferred}
     */
    public record Endpoint(
            @DefaultValue("25") int inflightCap,
            @DefaultValue("2") int burstSeconds,
            @DefaultValue("20s") Duration leaseTtl,
            @DefaultValue("1s") Duration maxGateWait) {
    }

    /**
     * Circuit breaker per endpoint (04-LLD §4.5).
     *
     * @param failureThreshold consecutive failures that open the circuit
     * @param openBase         first open period; doubles each time it re-opens without a success in between
     * @param openMax          cap on the open period
     * @param probeTimeout     a half-open probe that hasn't reported after this is presumed dead; the next caller
     *                         becomes the probe
     */
    public record Circuit(
            @DefaultValue("10") int failureThreshold,
            @DefaultValue("60s") Duration openBase,
            @DefaultValue("30m") Duration openMax,
            @DefaultValue("20s") Duration probeTimeout) {
    }

    public record Cache(@DefaultValue("30s") Duration endpointRefresh) {
    }

    /** @param allowedHosts hosts that skip the SSRF address check; empty in production (04-LLD §4.8) */
    public record Ssrf(@DefaultValue Set<String> allowedHosts) {
    }
}
