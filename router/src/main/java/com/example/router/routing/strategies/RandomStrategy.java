package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingStrategy;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

public class RandomStrategy implements RoutingStrategy {
    @Override
    public String name() { return "random"; }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        return replicas.get(ThreadLocalRandom.current().nextInt(replicas.size()));
    }
}
