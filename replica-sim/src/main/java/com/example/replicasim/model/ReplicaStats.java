package com.example.replicasim.model;

public record ReplicaStats(
        String replicaId,
        int    queueDepth,
        int    runningRequests,
        double kvCacheUsedPercent,           // real KV cache fill from vLLM Prometheus metrics
        double ewmPrefillMs,
        double ewmDecodeMs,
        double computeMemUsedPercent,        // synthetic: 0.25 + kvCache*0.5 + runningReqs*0.02
        long   totalProcessed,
        long   cacheHits,                    // requests where vLLM reported cached prompt-token reuse
        long   cacheMisses,
        double avgCachedTokens,              // EWM of cached prompt tokens per request
        double slotUtilization,              // vLLM KV cache usage (maps to gpu/cpu_cache_usage_perc)
        long   kvEvictions,                  // always 0 — vLLM manages evictions internally
        double avgSlotImportance,            // unused with vLLM, kept for API compat
        double ewmTimeToFirstTokenMs,
        String kvEvictionPolicy,             // "vllm-prefix-cache"
        String backend,                      // "vllm"
        boolean kvTransferEnabled,           // true when disaggregated-prefill KV transfer is configured
        String kvTransferBackend,            // "none", "nccl", "gloo", etc.
        String kvTransferRole,               // "none", "source", "target"
        double prefixCacheHitRate,           // vLLM prefix cache hit rate gauge (0.0–1.0)
        double cpuUsagePercent               // vLLM process CPU utilization (0.0–1.0)
) {}
