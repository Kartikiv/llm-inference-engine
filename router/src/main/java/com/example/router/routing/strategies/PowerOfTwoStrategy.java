package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingStrategy;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

public class PowerOfTwoStrategy implements RoutingStrategy {
    @Override
    public String name() { return "power-of-two"; }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        if (replicas.size() == 1) return replicas.get(0);
        int i = ThreadLocalRandom.current().nextInt(replicas.size());
        int j;
        do { j = ThreadLocalRandom.current().nextInt(replicas.size()); } while (j == i);
        ReplicaState a = replicas.get(i);
        ReplicaState b = replicas.get(j);
        return effectiveQueue(a) <= effectiveQueue(b) ? a : b;
    }

    private int effectiveQueue(ReplicaState r) {
        return r.getQueueDepth() + (int) r.getActiveRequests().get();
    }
}
