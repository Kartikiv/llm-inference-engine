package com.example.router.routing.strategies;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.AdaptiveWeightTuner;
import com.example.router.routing.AdaptiveWeights;
import com.example.router.routing.RoutingStrategy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Intelligent scoring strategy.
 *
 * score = W_QUEUE  × totalQueued
 *       + W_PROMPT × promptTokens × (1 − cacheHitFrac)   // cache-adjusted prefill
 *       + W_PREFILL × ewmPrefillMs                        // observed prefill signal
 *       + W_OUTPUT  × maxOutputTokens                     // always sequential decode
 *       + W_MEM     × [computeMem > THRESH ? 1 : 0]          // memory pressure flag
 *       − AFFINITY  × [affinityMatch ? 1 : 0]            // reward prefix cache hit
 *
 * Weights are adapted every 60 s by AdaptiveWeightTuner using EWM of prediction error.
 */
public class IntelligentStrategy implements RoutingStrategy {

    // Fallback cache hit fractions used when a replica has insufficient history (< 10 requests).
    // Once enough data exists, per-replica observed rates are used instead.
    private static final double DEFAULT_CACHE_HIT_FRAC = 0.85;
    private static final double DEFAULT_NO_CACHE_FRAC  = 0.05;
    private static final long   MIN_SAMPLES_FOR_OBSERVED = 10;

    private final AdaptiveWeightTuner weightTuner;

    public IntelligentStrategy(AdaptiveWeightTuner weightTuner) {
        this.weightTuner = weightTuner;
    }

    @Override
    public String name() { return "intelligent"; }

    /**
     * Softmax temperature (ms). Replicas whose score is within this range of the
     * best are meaningfully weighted; replicas far outside it get near-zero weight.
     * 300 ms means a 300 ms latency difference shifts ~63% of probability mass to
     * the better replica — good distribution without ignoring large quality gaps.
     */
    private static final double TEMPERATURE = 300.0;

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        AdaptiveWeights w = weightTuner.getWeights();
        long promptHash = promptHash(request.prompt());

        List<ReplicaState> shuffled = new ArrayList<>(replicas);
        Collections.shuffle(shuffled, ThreadLocalRandom.current());

        // Optimistic initialisation: cold replicas (no history) use the best known
        // prefill so they compete fairly instead of being stuck at the 2000 ms default.
        double bestKnownPrefill = shuffled.stream()
                .filter(r -> r.getTotalProcessed() > 0)
                .mapToDouble(ReplicaState::getEwmPrefillMs)
                .min()
                .orElse(200.0);

        double[] scores = new double[shuffled.size()];
        for (int i = 0; i < shuffled.size(); i++) {
            scores[i] = computeScore(shuffled.get(i), request, w, promptHash,
                    replicas.size(), bestKnownPrefill);
        }

        // Softmax weighted random selection: better replicas get proportionally more
        // traffic but don't monopolise — fixes the "celebrity problem" where argmin
        // always picks the same replica even when alternatives are nearly as good.
        double minScore = Double.MAX_VALUE;
        for (double s : scores) minScore = Math.min(minScore, s);

        double[] weights = new double[scores.length];
        double totalWeight = 0;
        for (int i = 0; i < scores.length; i++) {
            weights[i] = Math.exp(-(scores[i] - minScore) / TEMPERATURE);
            totalWeight += weights[i];
        }

        double rand = ThreadLocalRandom.current().nextDouble() * totalWeight;
        double cum = 0;
        for (int i = 0; i < shuffled.size(); i++) {
            cum += weights[i];
            if (rand < cum) return shuffled.get(i);
        }
        return shuffled.get(shuffled.size() - 1); // fallback (floating-point edge)
    }

    double computeScore(ReplicaState r, InferenceRequest req,
                        AdaptiveWeights w, long promptHash, int totalReplicas,
                        double bestKnownPrefill) {
        boolean affinityMatch = (Math.abs(promptHash) % totalReplicas) ==
                r.getId().hashCode() % totalReplicas;

        // Use per-replica observed cache hit rate when enough data exists;
        // fall back to defaults during cold-start.
        double cacheHitFrac;
        long totalReqs = r.getCacheHits() + r.getCacheMisses();
        if (totalReqs >= MIN_SAMPLES_FOR_OBSERVED) {
            double observedRate = r.getCacheHits() / (double) totalReqs;
            cacheHitFrac = affinityMatch ? observedRate : Math.max(DEFAULT_NO_CACHE_FRAC, 1.0 - observedRate);
        } else {
            cacheHitFrac = affinityMatch ? DEFAULT_CACHE_HIT_FRAC : DEFAULT_NO_CACHE_FRAC;
        }

        int effectiveQueue = r.getQueueDepth() + (int) r.getActiveRequests().get();
        boolean memPressure = r.getComputeMemUsedPercent() > weightTuner.getMemThreshold();

        // Warmup blend: a brand-new replica's EWM is dominated by its first 1-5
        // cold-load requests (~10s+ on CPU). Without this, the replica scores 4-5×
        // worse than warm peers, no traffic flows to it, and its EWM never improves
        // — the "cold-start lock-out" pattern. Blend toward bestKnownPrefill for the
        // first WARMUP_REQUESTS so it gets fair traffic until its EWM stabilises.
        long n = r.getTotalProcessed();
        final long WARMUP_REQUESTS = 10;
        double prefillMs;
        if (n == 0) {
            prefillMs = bestKnownPrefill;
        } else if (n < WARMUP_REQUESTS) {
            double ownWeight = (double) n / WARMUP_REQUESTS;
            prefillMs = (1.0 - ownWeight) * bestKnownPrefill + ownWeight * r.getEwmPrefillMs();
        } else {
            prefillMs = r.getEwmPrefillMs();
        }

        // Anti-celebrity cap: prevent EWM lock-out where one replica gets so
        // warm its EWM stays low forever and others get permanently shut out.
        // Without this, a stale slow-replica EWM gives ~0% of softmax weight
        // → no traffic → EWM never refreshes → permanent exclusion.
        // Tightened from 3× to 1.5× so slow replicas keep getting probe traffic
        // and their EWM can recover. The strategy still favours faster replicas
        // but the gap above 1.5× best gets clamped — meaningful 25-50% spread
        // even when one replica is genuinely 2-3× slower.
        double maxPrefillContribution = bestKnownPrefill * 1.5;
        prefillMs = Math.min(prefillMs, maxPrefillContribution);

        // Reward replicas that have been serving warm prompts recently:
        // avgCachedTokens is the EWM of llama.cpp cached prompt tokens.
        double cacheTokenBonus = w.wCacheTokens() * r.getAvgCachedTokens();

        return w.wQueue() * effectiveQueue
                + w.wPrompt() * req.promptTokens() * (1.0 - cacheHitFrac)
                + w.wPrefillEwm() * prefillMs
                + w.wOutput() * req.maxOutputTokens()
                + w.wMem() * (memPressure ? 1.0 : 0.0)
                - w.affinityBonus() * (affinityMatch ? 1.0 : 0.0)
                - cacheTokenBonus;
    }

    // Kept for tests that call the 6-arg overload directly
    double computeScore(ReplicaState r, InferenceRequest req,
                        AdaptiveWeights w, long promptHash, int totalReplicas) {
        return computeScore(r, req, w, promptHash, totalReplicas, r.getEwmPrefillMs());
    }

    /** FNV-1a 64-bit hash of the prompt prefix (first 256 chars). */
    static long promptHash(String prompt) {
        if (prompt == null || prompt.isEmpty()) return 0L;
        String prefix = prompt.substring(0, Math.min(256, prompt.length()));
        long hash = 0xcbf29ce484222325L;
        for (char c : prefix.toCharArray()) {
            hash ^= c;
            hash *= 0x100000001b3L;
        }
        return hash;
    }
}
