package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingStrategy;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Simple round-robin using an atomic counter.
 * O(1), zero allocations on the hot path.
 */
public class RoundRobinStrategy implements RoutingStrategy {

    private final AtomicInteger counter = new AtomicInteger(0);

    @Override
    public String name() { return "round-robin"; }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        int idx = Math.abs(counter.getAndIncrement() % replicas.size());
        return replicas.get(idx);
    }
}
