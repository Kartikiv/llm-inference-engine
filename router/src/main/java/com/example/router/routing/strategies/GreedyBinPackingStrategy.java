package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingStrategy;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * Greedy bin-packing strategy for the router.
 *
 * This does not batch inside llama.cpp. Instead, it chooses the replica whose
 * estimated remaining compute/memory bin best fits the incoming request. The
 * strategy is useful as a router-level approximation of max-compute packing:
 * keep hot replicas usefully full while avoiding replicas whose KV/memory bin
 * is already too tight for the request.
 *
 * Budgets are configurable and should be set to match the llama.cpp context
 * size (n_ctx) and hardware capabilities of the deployment.
 */
public class GreedyBinPackingStrategy implements RoutingStrategy {

    private final double vramTokenBudget;
    private final double flopTokenBudget;

    private final AtomicLong decisions = new AtomicLong();
    private final AtomicLong packed = new AtomicLong();
    private final DoubleAdder packingEfficiency = new DoubleAdder();

    public GreedyBinPackingStrategy() {
        this(8192.0, 4096.0);
    }

    public GreedyBinPackingStrategy(double vramTokenBudget, double flopTokenBudget) {
        this.vramTokenBudget = vramTokenBudget;
        this.flopTokenBudget = flopTokenBudget;
    }

    @Override
    public String name() {
        return "mell-bin-pack";
    }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        decisions.incrementAndGet();

        ReplicaState best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        double requestVram = estimateVramTokens(request);
        double requestFlops = estimateFlopTokens(request);

        for (ReplicaState replica : replicas) {
            double usedVram = estimateUsedVram(replica);
            double usedFlops = estimateUsedFlops(replica);
            double remainingVram = vramTokenBudget - usedVram;
            double remainingFlops = flopTokenBudget - usedFlops;

            boolean fits = requestVram <= remainingVram && requestFlops <= remainingFlops;
            double vramWaste = Math.max(0.0, remainingVram - requestVram) / vramTokenBudget;
            double flopWaste = Math.max(0.0, remainingFlops - requestFlops) / flopTokenBudget;
            double overloadPenalty = fits ? 0.0
                    : 10.0 + Math.max(0.0, requestVram - remainingVram) / vramTokenBudget
                    + Math.max(0.0, requestFlops - remainingFlops) / flopTokenBudget;
            double cacheBonus = Math.min(0.25, replica.getAvgCachedTokens() / Math.max(1.0, request.promptTokens()));
            double queuePenalty = (replica.getQueueDepth() + replica.getActiveRequests().get()) * 0.08;

            double score = overloadPenalty + vramWaste + flopWaste + queuePenalty - cacheBonus;
            if (score < bestScore) {
                bestScore = score;
                best = replica;
            }
        }

        if (best == null) {
            best = replicas.get(0);
        }

        packed.incrementAndGet();
        double efficiency = 1.0 - Math.min(1.0, bestScore);
        packingEfficiency.add(Math.max(0.0, efficiency));
        return best;
    }

    private static double estimateVramTokens(InferenceRequest request) {
        return request.promptTokens() + request.maxOutputTokens() * 0.35;
    }

    private static double estimateFlopTokens(InferenceRequest request) {
        return request.promptTokens() * 0.65 + request.maxOutputTokens();
    }

    private double estimateUsedVram(ReplicaState replica) {
        double cachePressure = replica.getKvCacheUsedPercent() * vramTokenBudget;
        double activePressure = replica.getActiveRequests().get() * 512.0;
        double queuePressure = replica.getQueueDepth() * 128.0;
        return cachePressure + activePressure + queuePressure;
    }

    private double estimateUsedFlops(ReplicaState replica) {
        return replica.getRunningRequests() * 512.0
                + replica.getActiveRequests().get() * 384.0
                + replica.getQueueDepth() * 96.0;
    }

    public long getDecisions() {
        return decisions.get();
    }

    public long getPacked() {
        return packed.get();
    }

    public double getAveragePackingEfficiency() {
        long count = Math.max(1, packed.get());
        return packingEfficiency.sum() / count;
    }
}
