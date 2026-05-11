package com.example.router.routing;

/**
 * Snapshot of the current adaptive scoring weights.
 * Immutable — the tuner produces a new instance every 60 s.
 */
public record AdaptiveWeights(
        double wQueue,          // ms cost per queued request ahead of us
        double wPrompt,         // ms cost per un-cached prompt token
        double wPrefillEwm,     // multiplier on observed EWM prefill latency
        double wOutput,         // ms cost per output token (always sequential)
        double wMem,            // flat penalty when memory exceeds threshold
        double affinityBonus,   // score reduction when FNV hash routes here
        double wCacheTokens     // score reduction per avg cached token (rewards warm slots)
) {
    /** Sensible defaults — tuner will refine these after seeing traffic. */
    public static AdaptiveWeights defaults() {
        return new AdaptiveWeights(90.0, 0.3, 1.0, 2.0, 500.0, 150.0, 0.8);
    }
}
