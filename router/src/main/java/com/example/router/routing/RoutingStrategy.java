package com.example.router.routing;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;

import java.util.List;

/**
 * Pluggable routing strategy. All implementations must be stateless and thread-safe
 * since they are called from many virtual threads simultaneously.
 */
public interface RoutingStrategy {

    /** Unique name used as a key in the strategy registry and in request overrides. */
    String name();

    /**
     * Select the best replica from the healthy list for the given request.
     * Must never return null.
     */
    ReplicaState select(List<ReplicaState> healthyReplicas, InferenceRequest request);
}
