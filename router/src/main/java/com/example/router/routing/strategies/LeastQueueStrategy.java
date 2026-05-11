package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingStrategy;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Power-of-Two Choices (P2C) least-queue strategy.
 *
 * Instead of scanning all N replicas (O(N)), we randomly sample 2 and pick
 * the one with the smaller combined queue + active count.
 * Provably achieves near-optimal balance at O(1) cost.
 */
public class LeastQueueStrategy implements RoutingStrategy {

    @Override
    public String name() { return "least-queue"; }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        if (replicas.size() == 1) return replicas.get(0);

        // Sample two distinct indices
        int size = replicas.size();
        int i = ThreadLocalRandom.current().nextInt(size);
        int j;
        do { j = ThreadLocalRandom.current().nextInt(size); } while (j == i);

        ReplicaState a = replicas.get(i);
        ReplicaState b = replicas.get(j);

        return effectiveQueue(a) <= effectiveQueue(b) ? a : b;
    }

    private int effectiveQueue(ReplicaState r) {
        return r.getQueueDepth() + (int) r.getActiveRequests().get();
    }
}
