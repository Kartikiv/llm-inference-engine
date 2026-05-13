package com.example.router.routing;

import com.example.router.exception.RouterException;
import com.example.router.migration.KvMigrationCoordinator;
import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaRegistry;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.strategies.MELLStrategy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stateless, thread-safe routing engine.
 * Dispatches to the appropriate RoutingStrategy and returns the chosen replica in &lt;1 µs.
 */
public class RoutingEngine {

    /**
     * Per-replica cap on in-flight requests at the router (bulkhead pattern).
     * Matches the replica's MAX_CONCURRENT=8 + small buffer. When a replica is at
     * its cap, the engine excludes it from candidates and re-runs the strategy,
     * so bursty load can't pile up on one replica before the strategy notices.
     */
    private static final int MAX_INFLIGHT_PER_REPLICA = 10;

    /**
     * Bulkhead admission counter for telemetry — tracks how many requests
     * had to be re-routed because the strategy's first pick was at capacity.
     */
    private final AtomicLong bulkheadRetries = new AtomicLong(0);

    private final Map<String, RoutingStrategy> strategies;
    private final ReplicaRegistry registry;
    private final String defaultStrategy;
    private final KvMigrationCoordinator migrationCoordinator;

    public RoutingEngine(Map<String, RoutingStrategy> strategies,
                         ReplicaRegistry registry,
                         String defaultStrategy,
                         KvMigrationCoordinator migrationCoordinator) {
        this.strategies = strategies;
        this.registry = registry;
        this.defaultStrategy = defaultStrategy;
        this.migrationCoordinator = migrationCoordinator;
    }

    public ReplicaState selectReplica(InferenceRequest request) {
        List<ReplicaState> healthy = registry.getHealthyReplicas();
        if (healthy.isEmpty()) {
            throw new RouterException.NoHealthyReplicaException();
        }

        String strategyName = resolveStrategyName(request);
        RoutingStrategy strategy = resolveStrategy(strategyName);

        // Bulkhead: try strategy.select, then atomically check the chosen
        // replica's in-flight count. If at cap, exclude it and re-select.
        // Stops when we find a replica with room OR all are saturated.
        Set<String> exhausted = new HashSet<>();
        List<ReplicaState> candidates = healthy;
        for (int attempt = 0; attempt < healthy.size(); attempt++) {
            MELLStrategy.Selection mellSelection = null;
            ReplicaState chosen;
            if ("mell".equals(strategyName) && strategy instanceof MELLStrategy mellStrategy) {
                mellSelection = mellStrategy.selectWithDecision(candidates, request);
                chosen = mellSelection.target();
            } else {
                chosen = strategy.select(candidates, request);
            }

            // Atomic compare-then-claim. If two concurrent threads both see
            // "9 in-flight, +1 = 10 OK", at most one of them lands ≤ cap; the
            // other rolls back and retries with this replica excluded.
            if (chosen.tryIncrementActive(MAX_INFLIGHT_PER_REPLICA)) {
                if (mellSelection != null) {
                    boolean migrated = false;
                    if (mellSelection.decision().shouldMigrate()) {
                        migrated = migrationCoordinator.migrate(
                                mellSelection.primary(), chosen, request, "mell");
                    }
                    ((MELLStrategy) strategy).recordMigrationDecision(mellSelection.decision(), migrated);
                } else if ("mell-bin-pack".equals(strategyName)) {
                    migrationCoordinator.migrateBestSource(healthy, chosen, request, "mell-bin-pack");
                }
                return chosen;
            }
            exhausted.add(chosen.getId());
            bulkheadRetries.incrementAndGet();

            // Rebuild candidate list without the saturated ones.
            candidates = new ArrayList<>();
            for (ReplicaState r : healthy) {
                if (!exhausted.contains(r.getId())) candidates.add(r);
            }
            if (candidates.isEmpty()) break;
        }

        // Every replica is at its in-flight cap. Tell the client to back off.
        int totalInflight = healthy.stream()
                .mapToInt(r -> (int) r.getActiveRequests().get()).sum();
        throw new RouterException.SystemOverloadedException(
                totalInflight, healthy.size() * MAX_INFLIGHT_PER_REPLICA);
    }

    public long getBulkheadRetries() { return bulkheadRetries.get(); }

    /**
     * Used by RequestHedger to get the second-best option excluding the primary.
     * Does NOT apply the bulkhead — hedging is best-effort.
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

    private String resolveStrategyName(InferenceRequest request) {
        String strategyName = (request.strategy() != null && !request.strategy().isBlank())
                ? request.strategy()
                : defaultStrategy;
        if ("least-loaded".equals(strategyName)) {
            strategyName = "least-queue";
        }
        if ("mell-no-migration".equals(strategyName)) {
            strategyName = "intelligent";
        }
        return strategyName;
    }

    private RoutingStrategy resolveStrategy(String strategyName) {
        RoutingStrategy strategy = strategies.get(strategyName);
        if (strategy == null) strategy = strategies.get(defaultStrategy);
        if (strategy == null) strategy = strategies.get("intelligent");
        if (strategy == null) {
            strategy = strategies.values().stream().findFirst()
                    .orElseThrow(RouterException.NoHealthyReplicaException::new);
        }
        return strategy;
    }
}
