package com.example.replicasim.model;

public record ReplicaStats(
        String replicaId,
        int    queueDepth,
        int    runningRequests,
        double kvCacheUsedPercent,
        double ewmPrefillMs,
        double ewmDecodeMs,
        double computeMemUsedPercent,
        long   totalProcessed,
        long   cacheHits,           // requests where tokens_cached > 0 (real llama.cpp signal)
        long   cacheMisses,
        double avgCachedTokens,     // EWM of tokens_cached per request
        double slotUtilization,     // fraction of llama.cpp slots currently busy (0.0–1.0)
        long   kvEvictions,
        double avgSlotImportance,
        double ewmTimeToFirstTokenMs,
        String kvEvictionPolicy
) {}
