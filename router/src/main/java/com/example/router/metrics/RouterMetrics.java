package com.example.router.metrics;

import com.example.router.model.InferenceRequest;
import com.example.router.model.InferenceResponse;
import com.example.router.proxy.AsyncProxyClient;
import com.example.router.replica.ReplicaRegistry;
import com.example.router.replica.ReplicaState;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.*;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registers and updates all 20+ Prometheus metrics.
 * Supports dynamic replica registration so gauges track newly added replicas.
 *
 * Metrics exposed:
 *   router_requests_total          (counter, tags: strategy, replica, status)
 *   router_request_duration        (timer,   tags: strategy, replica)
 *   router_routing_decision        (timer,   tags: strategy)
 *   router_hedged_requests_total   (counter, tags: primary, secondary, strategy)
 *   router_admission_rejected_total (counter, tags: reason)
 *   router_circuit_breaker_state   (gauge 0=CLOSED 1=HALF_OPEN 2=OPEN, tags: replica)
 *   router_replica_queue_depth     (gauge,   tags: replica)
 *   router_replica_healthy         (gauge 0/1, tags: replica)
 *   router_replica_draining        (gauge 0/1, tags: replica)
 *   router_active_requests         (gauge,   tags: replica)
 */
@Component
public class RouterMetrics {

    private final MeterRegistry registry;
    private final ReplicaRegistry replicaRegistry;
    private final AsyncProxyClient proxyClient;

    // Tracks meters per replica so they can be removed when a replica is deregistered
    private final ConcurrentHashMap<String, List<Meter>> replicaMeters = new ConcurrentHashMap<>();

    private final Counter admissionRejectedOverload;
    private final Counter admissionRejectedRateLimit;

    public RouterMetrics(MeterRegistry registry, ReplicaRegistry replicaRegistry,
                         AsyncProxyClient proxyClient) {
        this.registry = registry;
        this.replicaRegistry = replicaRegistry;
        this.proxyClient = proxyClient;

        this.admissionRejectedOverload = Counter.builder("router.admission.rejected.total")
                .tag("reason", "overload")
                .description("Requests rejected by admission controller")
                .register(registry);

        this.admissionRejectedRateLimit = Counter.builder("router.admission.rejected.total")
                .tag("reason", "rate_limit")
                .description("Requests rejected by admission controller")
                .register(registry);
    }

    @PostConstruct
    public void registerReplicaGauges() {
        for (var replica : replicaRegistry.getAllReplicas()) {
            registerGaugesForReplica(replica);
        }
    }

    /**
     * Register Prometheus gauges for one replica.
     * Called at startup for static replicas, and by AdminController for dynamic ones.
     * Idempotent — safe to call multiple times for the same replica id.
     */
    public void registerGaugesForReplica(ReplicaState replica) {
        if (replicaMeters.containsKey(replica.getId())) return;

        String id = replica.getId();
        List<Meter> meters = new ArrayList<>();

        meters.add(Gauge.builder("router.replica.queue.depth", replica,
                        r -> r.getQueueDepth() + r.getActiveRequests().get())
                .tag("replica", id)
                .description("Effective queue depth including in-flight requests")
                .register(registry));

        meters.add(Gauge.builder("router.replica.healthy", replica,
                        r -> r.isHealthy() ? 1.0 : 0.0)
                .tag("replica", id)
                .description("1 if replica is healthy and not draining")
                .register(registry));

        meters.add(Gauge.builder("router.replica.draining", replica,
                        r -> r.isDraining() ? 1.0 : 0.0)
                .tag("replica", id)
                .description("1 if replica is being drained (no new traffic routed)")
                .register(registry));

        meters.add(Gauge.builder("router.active.requests", replica,
                        r -> (double) r.getActiveRequests().get())
                .tag("replica", id)
                .description("In-flight requests currently proxied to this replica")
                .register(registry));

        meters.add(Gauge.builder("router.circuit.breaker.state", replica, r -> {
            CircuitBreaker cb = proxyClient.getCircuitBreaker(r.getId());
            return switch (cb.getState()) {
                case CLOSED -> 0.0;
                case HALF_OPEN -> 1.0;
                case OPEN -> 2.0;
                default -> -1.0;
            };
        })
                .tag("replica", id)
                .description("0=CLOSED, 1=HALF_OPEN, 2=OPEN")
                .register(registry));

        replicaMeters.put(id, meters);
    }

    /**
     * Remove all Prometheus meters for a deregistered replica.
     * Prevents stale gauges from lingering in /actuator/prometheus after removal.
     */
    public void removeGaugesForReplica(String replicaId) {
        List<Meter> meters = replicaMeters.remove(replicaId);
        if (meters != null) {
            meters.forEach(registry::remove);
        }
    }

    // ── Called by RouterController ───────────────────────────────────────────

    public void recordRequest(InferenceRequest req, InferenceResponse resp, long startNs) {
        double totalMs = (System.nanoTime() - startNs) / 1_000_000.0;
        String strategy = resp.strategyUsed() != null ? resp.strategyUsed() : "unknown";
        String replicaId = resp.replicaId() != null ? resp.replicaId() : "unknown";

        Counter.builder("router.requests.total")
                .tag("strategy", strategy)
                .tag("replica", replicaId)
                .tag("status", "success")
                .register(registry)
                .increment();

        Timer.builder("router.request.duration")
                .tag("strategy", strategy)
                .tag("replica", replicaId)
                .description("End-to-end request latency")
                .register(registry)
                .record(java.time.Duration.ofNanos((long) (totalMs * 1_000_000)));

        if (resp.timeToFirstTokenMs() > 0) {
            Timer.builder("router.request.ttft")
                    .tag("strategy", strategy)
                    .tag("replica", replicaId)
                    .description("Time to first token")
                    .register(registry)
                    .record(java.time.Duration.ofNanos((long) (resp.timeToFirstTokenMs() * 1_000_000)));
        }

        if (resp.kvEvicted()) {
            Counter.builder("router.kv.evictions.total")
                    .tag("strategy", strategy)
                    .tag("replica", replicaId)
                    .description("Requests that overwrote a low-value KV slot")
                    .register(registry)
                    .increment();
        }
    }

    public void recordRoutingDecision(String strategy, double decisionMs) {
        Timer.builder("router.routing.decision")
                .tag("strategy", strategy)
                .description("Time to pick a replica (µs range)")
                .register(registry)
                .record(java.time.Duration.ofNanos((long) (decisionMs * 1_000_000)));
    }

    public void recordError(String reason, String strategy) {
        Counter.builder("router.requests.total")
                .tag("strategy", strategy != null ? strategy : "unknown")
                .tag("replica", "none")
                .tag("status", "error_" + reason)
                .register(registry)
                .increment();
    }

    public void recordAdmissionRejectedOverload() { admissionRejectedOverload.increment(); }
    public void recordAdmissionRejectedRateLimit() { admissionRejectedRateLimit.increment(); }

    public void recordHedge(String primary, String secondary, String strategy) {
        Counter.builder("router.hedged.requests.total")
                .tag("primary", primary)
                .tag("secondary", secondary)
                .tag("strategy", strategy != null ? strategy : "unknown")
                .register(registry)
                .increment();
    }

    public void recordNoHedge(String replicaId, String strategy) {
        Counter.builder("router.requests.not.hedged.total")
                .tag("replica", replicaId)
                .tag("strategy", strategy != null ? strategy : "unknown")
                .register(registry)
                .increment();
    }
}
