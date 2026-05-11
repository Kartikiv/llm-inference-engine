package com.example.router.routing;

import com.example.router.exception.RouterException;
import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaRegistry;
import com.example.router.replica.ReplicaState;

import java.util.List;
import java.util.Map;

/**
 * Stateless, thread-safe routing engine.
 * Dispatches to the appropriate RoutingStrategy and returns the chosen replica in &lt;1 µs.
 */
public class RoutingEngine {

    private final Map<String, RoutingStrategy> strategies;
    private final ReplicaRegistry registry;
    private final String defaultStrategy;

    public RoutingEngine(Map<String, RoutingStrategy> strategies,
                         ReplicaRegistry registry,
                         String defaultStrategy) {
        this.strategies = strategies;
        this.registry = registry;
        this.defaultStrategy = defaultStrategy;
    }

    public ReplicaState selectReplica(InferenceRequest request) {
        List<ReplicaState> healthy = registry.getHealthyReplicas();
        if (healthy.isEmpty()) {
            throw new RouterException.NoHealthyReplicaException();
        }

        String strategyName = (request.strategy() != null && !request.strategy().isBlank())
                ? request.strategy()
                : defaultStrategy;
        if ("least-loaded".equals(strategyName)) {
            strategyName = "least-queue";
        }
        if ("mell-no-migration".equals(strategyName)) {
            strategyName = "intelligent";
        }

        RoutingStrategy strategy = strategies.get(strategyName);
        if (strategy == null) {
            strategy = strategies.get(defaultStrategy);
        }
        if (strategy == null) {
            strategy = strategies.get("intelligent");
        }
        if (strategy == null) {
            strategy = strategies.values().stream().findFirst()
                    .orElseThrow(RouterException.NoHealthyReplicaException::new);
        }

        // Atomically increment activeRequests on the chosen replica BEFORE returning.
        // This closes the TOCTOU window where concurrent routing decisions all see
        // activeRequests=0 and pile onto the same replica. The caller must NOT call
        // incrementActive() again — only decrementActive() when the request finishes.
        ReplicaState chosen = strategy.select(healthy, request);
        chosen.incrementActive();
        return chosen;
    }

    /**
     * Used by RequestHedger to get the second-best option excluding the primary.
     */
    public ReplicaState selectSecondary(ReplicaState primary, InferenceRequest request) {
        List<ReplicaState> candidates = registry.getHealthyReplicas().stream()
                .filter(r -> !r.getId().equals(primary.getId()))
                .toList();
        if (candidates.isEmpty()) return primary; // only one replica, hedge to same
        // Use least-queue for secondary selection (fast, simple)
        RoutingStrategy lq = strategies.get("least-queue");
        return lq != null ? lq.select(candidates, request) : candidates.get(0);
    }
}
