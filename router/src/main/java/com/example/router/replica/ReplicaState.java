package com.example.router.replica;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Live state of a single replica. All fields written by StatsPoller
 * and read by RoutingEngine on the hot path — no locks.
 */
public class ReplicaState {

    private final String id;
    private final String baseUrl;
    private final boolean slow;     // heterogeneous replica flag (2× latency)
    private final boolean dynamic;  // registered at runtime via AdminController; auto-removed on sustained failure

    // Written by StatsPoller (volatile for visibility)
    private volatile boolean healthy = true;
    private volatile boolean draining = false;  // set by admin to stop new traffic
    private volatile int queueDepth = 0;
    private volatile int runningRequests = 0;
    private volatile double kvCacheUsedPercent = 0.0;
    private volatile double ewmPrefillMs = 50.0;
    private volatile double ewmDecodeMs = 3.0;
    private volatile double computeMemUsedPercent = 0.5;
    private volatile long consecutiveFailures = 0;
    private volatile long lastPollMs = 0;
    private volatile long   cacheHits       = 0;
    private volatile long   cacheMisses     = 0;
    private volatile long   totalProcessed  = 0;
    private volatile double avgCachedTokens = 0.0;  // EWM cached prompt tokens per request
    private volatile double slotUtilization = 0.0;  // compatibility field: vLLM KV usage
    private volatile long   kvEvictions     = 0;
    private volatile double avgSlotImportance = 0.0;
    private volatile double ewmTimeToFirstTokenMs = 0.0;
    private volatile String kvEvictionPolicy = "vllm-prefix-cache";
    private volatile String backend = "vllm";
    private volatile boolean kvTransferEnabled = false;
    private volatile String kvTransferBackend = "none";
    private volatile String kvTransferRole = "none";
    private volatile double prefixCacheHitRate = 0.0;  // vLLM prefix cache hit rate gauge (0.0–1.0)
    private volatile double cpuUsagePercent = 0.0;    // vLLM process CPU utilization (0.0–1.0)

    // Written by routing engine / proxy client (lock-free)
    private final AtomicLong activeRequests = new AtomicLong(0);
    private final AtomicLong totalForwarded = new AtomicLong(0);

    // Grace period: don't auto-evict within 2 minutes of registration
    private final long registeredAtMs = System.currentTimeMillis();

    public ReplicaState(String id, String baseUrl, boolean slow) {
        this(id, baseUrl, slow, false);
    }

    public ReplicaState(String id, String baseUrl, boolean slow, boolean dynamic) {
        this.id = id;
        this.baseUrl = baseUrl;
        this.slow = slow;
        this.dynamic = dynamic;
    }

    public long getRegisteredAtMs() { return registeredAtMs; }

    // ── getters ─────────────────────────────────────────────────────────────

    public String getId() { return id; }
    public String getBaseUrl() { return baseUrl; }
    public boolean isSlow() { return slow; }
    public boolean isDynamic() { return dynamic; }
    /** Returns true only when the replica is reachable AND not being drained. */
    public boolean isHealthy() { return healthy && !draining; }
    public boolean isDraining() { return draining; }
    public void setDraining(boolean draining) { this.draining = draining; }
    public int getQueueDepth() { return queueDepth; }
    public int getRunningRequests() { return runningRequests; }
    public double getKvCacheUsedPercent() { return kvCacheUsedPercent; }
    public double getEwmPrefillMs() { return ewmPrefillMs; }
    public double getEwmDecodeMs() { return ewmDecodeMs; }
    public double getComputeMemUsedPercent() { return computeMemUsedPercent; }
    public long getConsecutiveFailures() { return consecutiveFailures; }
    public long getLastPollMs() { return lastPollMs; }
    public long   getCacheHits()       { return cacheHits; }
    public long   getCacheMisses()     { return cacheMisses; }
    public long   getTotalProcessed()  { return totalProcessed; }
    public double getAvgCachedTokens() { return avgCachedTokens; }
    public double getSlotUtilization() { return slotUtilization; }
    public long getKvEvictions() { return kvEvictions; }
    public double getAvgSlotImportance() { return avgSlotImportance; }
    public double getEwmTimeToFirstTokenMs() { return ewmTimeToFirstTokenMs; }
    public String getKvEvictionPolicy() { return kvEvictionPolicy; }
    public String getBackend() { return backend; }
    public boolean isKvTransferEnabled() { return kvTransferEnabled; }
    public String getKvTransferBackend() { return kvTransferBackend; }
    public String getKvTransferRole() { return kvTransferRole; }
    public double getPrefixCacheHitRate() { return prefixCacheHitRate; }
    public double getCpuUsagePercent() { return cpuUsagePercent; }
    public AtomicLong getActiveRequests() { return activeRequests; }
    public long getTotalForwarded() { return totalForwarded.get(); }

    // ── setters (called only from StatsPoller) ───────────────────────────────

    public void updateFromStats(int queueDepth, int runningRequests,
                                double kvCacheUsedPercent, double ewmPrefillMs,
                                double ewmDecodeMs, double computeMemUsedPercent,
                                long cacheHits, long cacheMisses, long totalProcessed,
                                double avgCachedTokens, double slotUtilization,
                                long kvEvictions, double avgSlotImportance,
                                double ewmTimeToFirstTokenMs,
                                String kvEvictionPolicy,
                                String backend,
                                boolean kvTransferEnabled,
                                String kvTransferBackend,
                                String kvTransferRole,
                                double prefixCacheHitRate,
                                double cpuUsagePercent) {
        this.queueDepth       = queueDepth;
        this.runningRequests  = runningRequests;
        this.kvCacheUsedPercent = kvCacheUsedPercent;
        this.ewmPrefillMs     = ewmPrefillMs;
        this.ewmDecodeMs      = ewmDecodeMs;
        this.computeMemUsedPercent = computeMemUsedPercent;
        this.cacheHits        = cacheHits;
        this.cacheMisses      = cacheMisses;
        this.totalProcessed   = totalProcessed;
        this.avgCachedTokens  = avgCachedTokens;
        this.slotUtilization  = slotUtilization;
        this.kvEvictions      = kvEvictions;
        this.avgSlotImportance = avgSlotImportance;
        this.ewmTimeToFirstTokenMs = ewmTimeToFirstTokenMs;
        this.kvEvictionPolicy = kvEvictionPolicy != null ? kvEvictionPolicy : "vllm-prefix-cache";
        this.backend = backend != null && !backend.isBlank() ? backend : "vllm";
        this.kvTransferEnabled = kvTransferEnabled;
        this.kvTransferBackend = kvTransferBackend != null && !kvTransferBackend.isBlank()
                ? kvTransferBackend : "none";
        this.kvTransferRole = kvTransferRole != null && !kvTransferRole.isBlank()
                ? kvTransferRole : "none";
        this.prefixCacheHitRate = prefixCacheHitRate;
        this.cpuUsagePercent = cpuUsagePercent;
        this.consecutiveFailures = 0;
        this.healthy  = true;
        this.lastPollMs = System.currentTimeMillis();
    }

    public void recordPollFailure() {
        this.consecutiveFailures++;
        if (this.consecutiveFailures >= 3) {
            this.healthy = false;
        }
    }

    // ── routing counters ─────────────────────────────────────────────────────

    public void incrementActive() { activeRequests.incrementAndGet(); totalForwarded.incrementAndGet(); }
    public void decrementActive() { activeRequests.decrementAndGet(); }

    /**
     * Try to atomically reserve an in-flight slot, bounded by {@code maxInflight}.
     * Returns true if the slot was claimed (caller must call {@link #decrementActive()}
     * later); false if the replica was already at or above the cap.
     */
    public boolean tryIncrementActive(int maxInflight) {
        long after = activeRequests.incrementAndGet();
        if (after <= maxInflight) {
            totalForwarded.incrementAndGet();
            return true;
        }
        activeRequests.decrementAndGet();
        return false;
    }

    @Override
    public String toString() {
        return "Replica{id=%s, healthy=%b, queue=%d, running=%d, prefillEwm=%.1fms}".formatted(
                id, healthy, queueDepth, runningRequests, ewmPrefillMs);
    }
}
