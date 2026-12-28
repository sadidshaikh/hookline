package dev.hookline.worker.delivery;

import dev.hookline.worker.config.WorkerProperties;
import dev.hookline.worker.delivery.Classification.CircuitSignal;
import java.util.List;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Runs the two Lua scripts around every POST (docs/04-low-level-design.md §4.5): {@code lua/gate.lua} before,
 * {@code lua/result.lua} after. The rules themselves live in the scripts; this class only passes arguments and
 * reads the answer.
 *
 * <p>Errors are not handled here. The caller fails closed on the gate (waits for Redis) and ignores errors on the
 * result (the lease expires on its own), per 05 §1.2.
 */
@Component
public class Gate {

    /** What the gate said. {@code millis}: how long until trying again makes sense (OPEN, WAIT). */
    public record Decision(Kind kind, long millis) {
        public enum Kind { OK, PROBE, OPEN, DEFER, WAIT }
    }

    private static final RedisScript<List> GATE = RedisScript.of(new ClassPathResource("lua/gate.lua"), List.class);
    private static final RedisScript<List> RESULT = RedisScript.of(new ClassPathResource("lua/result.lua"), List.class);

    /** What the result script did to the circuit. */
    public enum CircuitChange { NONE, OPENED, CLOSED }

    private final StringRedisTemplate redis;
    private final WorkerProperties.Endpoint limits;
    private final WorkerProperties.Circuit circuit;

    public Gate(StringRedisTemplate redis, WorkerProperties properties) {
        this.redis = redis;
        this.limits = properties.endpoint();
        this.circuit = properties.circuit();
    }

    /** @throws org.springframework.dao.DataAccessException if Redis can't be reached */
    public Decision acquire(UUID endpointId, int ratePerSec, UUID attemptId) {
        List<?> reply = redis.execute(GATE, keys(endpointId, true),
                attemptId.toString(),
                Integer.toString(limits.inflightCap()),
                Long.toString(limits.leaseTtl().toMillis()),
                Integer.toString(ratePerSec),
                Integer.toString(ratePerSec * limits.burstSeconds()),
                Long.toString(circuit.probeTimeout().toMillis()));
        String code = String.valueOf(reply.get(0));
        long n = ((Number) reply.get(1)).longValue();
        return switch (code) {
            case "OK" -> new Decision(n == 1 ? Decision.Kind.PROBE : Decision.Kind.OK, 0);
            case "OPEN" -> new Decision(Decision.Kind.OPEN, n);
            case "DEFER" -> new Decision(Decision.Kind.DEFER, 0);
            case "WAIT" -> new Decision(Decision.Kind.WAIT, n);
            default -> throw new IllegalStateException("gate.lua returned " + reply);
        };
    }

    /**
     * Frees the lease and updates the circuit. {@code NONE} (no call was made) only frees the lease.
     *
     * @return whether this result opened or closed the circuit
     * @throws org.springframework.dao.DataAccessException if Redis can't be reached
     */
    public CircuitChange release(UUID endpointId, UUID attemptId, CircuitSignal signal) {
        String forCircuit = signal == CircuitSignal.NONE ? CircuitSignal.NEUTRAL.name() : signal.name();
        List<?> reply = redis.execute(RESULT, keys(endpointId, false),
                attemptId.toString(),
                forCircuit,
                Integer.toString(circuit.failureThreshold()),
                Long.toString(circuit.openBase().toMillis()),
                Long.toString(circuit.openMax().toMillis()));
        return switch (String.valueOf(reply.get(1))) {
            case "opened" -> CircuitChange.OPENED;
            case "closed" -> CircuitChange.CLOSED;
            default -> CircuitChange.NONE;
        };
    }

    /** The {id} hash tag puts an endpoint's keys on one Redis Cluster slot. */
    private static List<String> keys(UUID endpointId, boolean withRateLimit) {
        String prefix = "ep:{" + endpointId + "}:";
        return withRateLimit
                ? List.of(prefix + "cb", prefix + "inflight", prefix + "rl")
                : List.of(prefix + "cb", prefix + "inflight");
    }
}
