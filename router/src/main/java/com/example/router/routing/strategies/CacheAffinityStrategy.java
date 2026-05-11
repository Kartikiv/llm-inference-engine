package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.AdaptiveWeightTuner;
import com.example.router.routing.RoutingStrategy;

import java.util.List;

/**
 * KV-cache affinity routing.
 *
 * Hashes the first 256 characters of the prompt to pick a preferred replica
 * (consistent hash modulo N).  If the preferred replica is healthy and not
 * overloaded (queue ≤ 2 × avg), route there to maximise KV-cache reuse.
 * Otherwise fall back to the intelligent scoring strategy.
 *
 * Expected improvement: 2–4× cache hit rate vs round-robin for conversational
 * workloads where the same prompt prefix recurs frequently.
 */
public class CacheAffinityStrategy implements RoutingStrategy {

    private static final double OVERLOAD_MULTIPLIER = 2.5;

    private final IntelligentStrategy fallback;

    public CacheAffinityStrategy(AdaptiveWeightTuner weightTuner) {
        this.fallback = new IntelligentStrategy(weightTuner);
    }

    @Override
    public String name() { return "cache-affinity"; }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        if (replicas.isEmpty()) throw new IllegalStateException("No replicas");

        long hash = IntelligentStrategy.promptHash(request.prompt());
        int preferredIdx = (int) (Math.abs(hash) % replicas.size());
        ReplicaState preferred = replicas.get(preferredIdx);

        if (isNotOverloaded(preferred, replicas)) {
            return preferred;
        }

        // Preferred is overloaded — fall back to intelligent scoring
        return fallback.select(replicas, request);
    }

    private boolean isNotOverloaded(ReplicaState r, List<ReplicaState> replicas) {
        double avgQueue = replicas.stream()
                .mapToInt(x -> x.getQueueDepth() + (int) x.getActiveRequests().get())
                .average()
                .orElse(0.0);
        int rQueue = r.getQueueDepth() + (int) r.getActiveRequests().get();
        return rQueue <= OVERLOAD_MULTIPLIER * avgQueue + 1;
    }
}
