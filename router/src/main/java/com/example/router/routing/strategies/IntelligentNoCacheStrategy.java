package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingStrategy;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

public class IntelligentNoCacheStrategy implements RoutingStrategy {
    @Override
    public String name() { return "intelligent-no-cache"; }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        ReplicaState best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (ReplicaState r : replicas) {
            double score = (r.getQueueDepth() + r.getActiveRequests().get()) * 120.0
                    + r.getEwmPrefillMs()
                    + r.getEwmDecodeMs() * request.maxOutputTokens()
                    + (r.getComputeMemUsedPercent() > 0.85 ? 500.0 : 0.0)
                    + ThreadLocalRandom.current().nextDouble(0, 1);
            if (score < bestScore) {
                bestScore = score;
                best = r;
            }
        }
        return best != null ? best : replicas.get(0);
    }
}
