package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingStrategy;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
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
 * Budgets are configurable and should be set to match the llama.cpp context window
 * and hardware capabilities of the deployment.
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

    /**
     * Softmax temperature for picking a replica from scores. Hard argmin let the
     * single "best" replica monopolise traffic — once it accrued cacheBonus, it
     * always won, and other replicas never got probed (the "celebrity problem"
     * IntelligentStrategy's comment specifically warns about). Softmax with this
     * temperature keeps the better-fit replicas favoured while still exploring.
     */
    private static final double TEMPERATURE = 0.25;

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        decisions.incrementAndGet();

        double requestVram = estimateVramTokens(request);
        double requestFlops = estimateFlopTokens(request);

        double[] scores = new double[replicas.size()];
        for (int i = 0; i < replicas.size(); i++) {
            ReplicaState replica = replicas.get(i);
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

            scores[i] = overloadPenalty + vramWaste + flopWaste + queuePenalty - cacheBonus;
        }

        // Softmax-weighted random selection: better-fit replicas get more traffic
        // but every replica retains a non-zero chance of being picked.
        double minScore = Double.POSITIVE_INFINITY;
        for (double s : scores) minScore = Math.min(minScore, s);

        double[] weights = new double[scores.length];
        double totalWeight = 0;
        for (int i = 0; i < scores.length; i++) {
            weights[i] = Math.exp(-(scores[i] - minScore) / TEMPERATURE);
            totalWeight += weights[i];
        }

        double rand = ThreadLocalRandom.current().nextDouble() * totalWeight;
        double cum = 0;
        ReplicaState chosen = replicas.get(replicas.size() - 1);
        double chosenScore = scores[scores.length - 1];
        for (int i = 0; i < replicas.size(); i++) {
            cum += weights[i];
            if (rand < cum) {
                chosen = replicas.get(i);
                chosenScore = scores[i];
                break;
            }
        }

        packed.incrementAndGet();
        double efficiency = 1.0 - Math.min(1.0, chosenScore);
        packingEfficiency.add(Math.max(0.0, efficiency));
        return chosen;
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
