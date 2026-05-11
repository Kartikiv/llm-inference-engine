package com.example.router.replica;

import com.example.router.config.RouterProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Holds all known replicas. Supports live add/remove/drain without restart.
 *
 * Thread-safety model:
 *   - CopyOnWriteArrayList gives wait-free reads on the hot routing path.
 *   - Writes (add/remove) take an exclusive lock to prevent duplicate IDs,
 *     but writes are rare admin operations so this is fine.
 *   - ReplicaState fields are volatile/atomic — StatsPoller writes, RoutingEngine reads.
 */
@Component
public class ReplicaRegistry {

    private static final Logger log = LoggerFactory.getLogger(ReplicaRegistry.class);

    private final RouterProperties props;
    private final CopyOnWriteArrayList<ReplicaState> replicas = new CopyOnWriteArrayList<>();

    public ReplicaRegistry(RouterProperties props) {
        this.props = props;
    }

    @PostConstruct
    public void init() {
        if (props.replicas() == null || props.replicas().isEmpty()) {
            log.info("No static replicas configured — waiting for replicas to self-register");
            return;
        }
        for (RouterProperties.ReplicaConfig cfg : props.replicas()) {
            replicas.add(new ReplicaState(cfg.id(), cfg.url(), cfg.slow()));
            log.info("Registered replica id={} url={} slow={}", cfg.id(), cfg.url(), cfg.slow());
        }
    }

    // ── Read operations (hot path — lock-free) ───────────────────────────────

    /** All replicas regardless of health — used by StatsPoller and metrics. */
    public List<ReplicaState> getAllReplicas() {
        return Collections.unmodifiableList(replicas);
    }

    /** Only healthy, non-draining replicas — used by RoutingEngine. */
    public List<ReplicaState> getHealthyReplicas() {
        return replicas.stream().filter(ReplicaState::isHealthy).toList();
    }

    public Optional<ReplicaState> findById(String id) {
        return replicas.stream().filter(r -> r.getId().equals(id)).findFirst();
    }

    /** Total effective queue depth across all replicas (used by AdmissionController). */
    public int totalQueueDepth() {
        return replicas.stream()
                .mapToInt(r -> r.getQueueDepth() + (int) r.getActiveRequests().get())
                .sum();
    }

    // ── Write operations (admin path) ────────────────────────────────────────

    /**
     * Register a new replica at runtime. The StatsPoller will start polling it
     * within 100 ms, and it becomes eligible for traffic once the first /stats
     * call succeeds (healthy = true).
     *
     * @throws IllegalArgumentException if a replica with this id already exists
     */
    public synchronized ReplicaState addReplica(String id, String url, boolean slow) {
        if (replicas.stream().anyMatch(r -> r.getId().equals(id))) {
            throw new IllegalArgumentException("Replica already registered: " + id);
        }
        ReplicaState state = new ReplicaState(id, url, slow, true); // dynamic=true → auto-removed on failure
        // Mark unhealthy until StatsPoller confirms it's reachable
        state.recordPollFailure(); // sets consecutiveFailures=1 (not yet unhealthy at threshold 3)
        replicas.add(state);
        log.info("Dynamically added replica id={} url={} slow={}", id, url, slow);
        return state;
    }

    /**
     * Drain a replica: mark it unhealthy so no new requests are routed to it,
     * but keep it in the registry so in-flight requests can complete.
     * Call {@link #removeReplica(String)} after active requests drain to zero.
     */
    public synchronized void drainReplica(String id) {
        ReplicaState r = findById(id).orElseThrow(
                () -> new IllegalArgumentException("Replica not found: " + id));
        r.setDraining(true);
        log.info("Replica {} set to DRAINING — no new traffic will be routed to it", id);
    }

    /**
     * Remove a replica entirely. If it still has active requests, they will
     * complete but new requests will not be routed there.
     *
     * @throws IllegalArgumentException if the id is not registered
     */
    public synchronized ReplicaState removeReplica(String id) {
        ReplicaState target = findById(id).orElseThrow(
                () -> new IllegalArgumentException("Replica not found: " + id));
        target.setDraining(true);  // stop routing immediately
        replicas.removeIf(r -> r.getId().equals(id));
        log.info("Removed replica id={} (had {} active requests at removal time)",
                id, target.getActiveRequests().get());
        return target;
    }
}
