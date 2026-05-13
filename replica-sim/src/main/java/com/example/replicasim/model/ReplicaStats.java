package com.example.replicasim.model;

public record ReplicaStats(
        String replicaId,
        int    queueDepth,
        int    runningRequests,
        double kvCacheUsedPercent,           // real KV cache fill from llama.cpp /slots
        double ewmPrefillMs,
        double ewmDecodeMs,
        double computeMemUsedPercent,        // synthetic: 0.25 + kvCache*0.5 + runningReqs*0.02
        long   totalProcessed,
        long   cacheHits,                    // requests where llama.cpp reported cached prompt-token reuse
        long   cacheMisses,
        double avgCachedTokens,              // EWM of cached prompt tokens per request
        double slotUtilization,              // fraction of llama.cpp slots currently busy
        long   kvEvictions,
        double avgSlotImportance,
        double ewmTimeToFirstTokenMs,
        String kvEvictionPolicy,
        String backend,
        boolean kvTransferEnabled,
        String kvTransferBackend,
        String kvTransferRole,
        double prefixCacheHitRate,
        double cpuUsagePercent
) {}
