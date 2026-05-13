package com.example.replicasim.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Manages llama.cpp KV-cache slot assignments across concurrent requests.
 *
 * llama.cpp server runs with --parallel N, giving N independent KV-cache slots.
 * Each slot retains the K/V tensors from its last prompt so that if the next
 *
 * request shares a long common prefix, prefill is skipped for those tokens.
 *
 * This scheduler tracks which prompt prefix is currently cached in each slot
 * and, for every incoming request, picks the slot whose cached prefix is the
 * longest match for the new prompt. Ties are broken by recency (LRU).
 *
 * When all slots are busy the scheduler returns slotId = -1, telling the caller
 * to pass id_slot=-1 in the llama.cpp request so the server picks any free slot
 * itself (cache locality is sacrificed for availability).
 *
 * Thread-safe: all state is guarded by a single ReentrantLock (contention is
 * negligible because we hold the lock only for array scans of N ≤ 8 entries).
 */
public class KVSlotScheduler {

    private static final Logger log = LoggerFactory.getLogger(KVSlotScheduler.class);

    /** Characters of prompt prefix we compare for slot affinity. */
    private static final int PREFIX_CHARS = 512;

    /** Rough tokenisation constant: average English word is ~4 characters. */
    private static final double CHARS_PER_TOKEN = 4.0;

    private final int numSlots;
    private volatile EvictionPolicy evictionPolicy;
    private final String[]  cachedPrefix;   // prefix cached in slot i after its last request
    private final long[]    lastUsedMs;     // wall-clock time the slot last completed a request
    private final boolean[] busy;           // true while a request is in-flight on slot i
    private final long[]    reuseHits;      // how often this slot produced meaningful reuse
    private final double[]  importance;     // reuse-based heuristic for slot cache value (reuse count + recency)
    private long evictions;

    /** Optional tokenizer for accurate token counts. Falls back to chars/4 if null. */
    private volatile TokenCountCache tokenCountCache;

    private final ReentrantLock lock = new ReentrantLock();

    public KVSlotScheduler(int numSlots) {
        this(numSlots, EvictionPolicy.WEIGHTED);
    }

    public KVSlotScheduler(int numSlots, EvictionPolicy evictionPolicy) {
        this.numSlots    = numSlots;
        this.evictionPolicy = evictionPolicy != null ? evictionPolicy : EvictionPolicy.WEIGHTED;
        this.cachedPrefix = new String[numSlots];
        this.lastUsedMs   = new long[numSlots];
        this.busy         = new boolean[numSlots];
        this.reuseHits    = new long[numSlots];
        this.importance   = new double[numSlots];
        Arrays.fill(cachedPrefix, "");
    }

    /**
     * Assigns the best available slot for the given prompt.
     *
     * Selection order:
     *  1. Free slot with the longest common prefix  → maximum KV reuse
     *  2. Any other free slot (shortest wait)       → no reuse but no delay
     *  3. slotId = -1 when all slots are busy       → let llama.cpp decide
     *
     * @return SlotAssignment with the chosen slotId and estimated cached tokens.
     *         estimatedCachedTokens is approximate (character-count / 4); the
     *         actual value is reported by llama.cpp in the response field
     *         {@code tokens_cached}.
     */
    public SlotAssignment assign(String prompt) {
        String prefix = truncate(prompt);
        lock.lock();
        try {
            int bestSlot  = -1;
            int bestMatch = -1;

            for (int i = 0; i < numSlots; i++) {
                if (busy[i]) continue;
                int match = commonPrefixLen(prefix, cachedPrefix[i]);
                if (match > bestMatch ||
                        (match == bestMatch && slotValue(i) > slotValue(bestSlot))) {
                    bestMatch = match;
                    bestSlot  = i;
                }
            }

            if (bestSlot < 0) {
                // All slots busy — caller should send id_slot:-1
                log.debug("All {} slots busy; falling back to id_slot=-1", numSlots);
                return new SlotAssignment(-1, 0, false, 0.0);
            }

            if (bestMatch == 0) {
                if (evictionPolicy == EvictionPolicy.KNAPSACK) {
                    bestSlot = chooseKnapsackVictim(prefix);
                } else if (evictionPolicy == EvictionPolicy.LRU) {
                    bestSlot = chooseLruVictim();
                }
            }

            boolean evicted = !cachedPrefix[bestSlot].isEmpty() && bestMatch == 0;
            if (evicted) {
                evictions++;
                reuseHits[bestSlot] = 0;
                importance[bestSlot] *= 0.35;
            }

            busy[bestSlot]       = true;
            lastUsedMs[bestSlot] = System.currentTimeMillis();

            int estimatedCached = bestMatch > 0 ? estimateTokens(prefix.substring(0, bestMatch)) : 0;
            log.debug("Assigned slot={} prefixMatch={}chars (~{}tok) evicted={} policy={}",
                    bestSlot, bestMatch, estimatedCached, evicted, evictionPolicy);
            return new SlotAssignment(bestSlot, estimatedCached, evicted, importance[bestSlot]);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reserves the best non-busy slot that already contains a matching prefix.
     * Used for save/export operations so migration never snapshots a slot that is
     * actively generating or a slot that cannot help the target.
     */
    public SlotAssignment reserveBestMatchForExport(String prompt, int minEstimatedTokens) {
        String prefix = truncate(prompt);
        lock.lock();
        try {
            int bestSlot = -1;
            int bestMatch = 0;
            for (int i = 0; i < numSlots; i++) {
                if (busy[i]) continue;
                int match = commonPrefixLen(prefix, cachedPrefix[i]);
                if (match > bestMatch) {
                    bestMatch = match;
                    bestSlot = i;
                }
            }
            if (bestSlot < 0) {
                return new SlotAssignment(-1, 0, false, 0.0);
            }
            int estimatedCached = estimateTokens(prefix.substring(0, bestMatch));
            if (estimatedCached < minEstimatedTokens) {
                return new SlotAssignment(-1, estimatedCached, false, 0.0);
            }
            busy[bestSlot] = true;
            return new SlotAssignment(bestSlot, estimatedCached, false, importance[bestSlot]);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reserves a free target slot for restore/import. When no empty slot exists,
     * evicts the lowest-value free slot according to the active policy.
     */
    public SlotAssignment reserveForRestore(String prompt) {
        String prefix = truncate(prompt);
        lock.lock();
        try {
            int bestSlot = -1;
            for (int i = 0; i < numSlots; i++) {
                if (busy[i]) continue;
                if (cachedPrefix[i].isEmpty()) {
                    bestSlot = i;
                    break;
                }
            }
            if (bestSlot < 0) {
                bestSlot = evictionPolicy == EvictionPolicy.LRU
                        ? chooseLruVictim()
                        : chooseKnapsackVictim(prefix);
            }
            if (bestSlot < 0) {
                return new SlotAssignment(-1, 0, false, 0.0);
            }
            boolean evicted = !cachedPrefix[bestSlot].isEmpty();
            if (evicted) {
                evictions++;
                reuseHits[bestSlot] = 0;
                importance[bestSlot] *= 0.35;
            }
            busy[bestSlot] = true;
            lastUsedMs[bestSlot] = System.currentTimeMillis();
            return new SlotAssignment(bestSlot, 0, evicted, importance[bestSlot]);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Must be called after every request completes (or fails).
     * Updates the cached prefix for the slot so future requests can match it.
     *
     * @param slotId     the slot returned by {@link #assign}; ignored if < 0
     * @param fullPrompt the full prompt that was just processed
     */
    public void release(int slotId, String fullPrompt) {
        release(slotId, fullPrompt, 0);
    }

    /**
     * Releases a slot and updates its weighted value.
     *
     * llama.cpp does not expose per-head attention scores through the HTTP API.
     * This is the practical approximation used by the project: cached-token
     * reuse is the attention-value signal, recency is the decay term, and prompt
     * length bounds how much KV memory the slot represents. Low-value slots are
     * evicted first when a cold prompt must overwrite existing cache.
     */
    public void release(int slotId, String fullPrompt, int actualCachedTokens) {
        if (slotId < 0 || slotId >= numSlots) return;
        lock.lock();
        try {
            busy[slotId]         = false;
            cachedPrefix[slotId] = truncate(fullPrompt);
            lastUsedMs[slotId]   = System.currentTimeMillis();
            if (actualCachedTokens > 0) {
                reuseHits[slotId]++;
            }
            double promptTokens = estimateTokens(cachedPrefix[slotId]);
            double reuseScore = Math.log1p(Math.max(0, actualCachedTokens));
            double hitScore = Math.log1p(reuseHits[slotId]);
            double sizePenalty = Math.log1p(Math.max(1.0, promptTokens)) * 0.08;
            importance[slotId] = 0.75 * importance[slotId]
                    + 0.25 * Math.max(0.0, reuseScore + hitScore - sizePenalty);
        } finally {
            lock.unlock();
        }
    }

    public void releaseReservation(int slotId) {
        if (slotId < 0 || slotId >= numSlots) return;
        lock.lock();
        try {
            busy[slotId] = false;
            lastUsedMs[slotId] = System.currentTimeMillis();
        } finally {
            lock.unlock();
        }
    }

    public void markRestored(int slotId, String fullPrompt, int restoredTokens) {
        if (slotId < 0 || slotId >= numSlots) return;
        lock.lock();
        try {
            busy[slotId] = false;
            cachedPrefix[slotId] = truncate(fullPrompt);
            lastUsedMs[slotId] = System.currentTimeMillis();
            reuseHits[slotId]++;
            double reuseScore = Math.log1p(Math.max(0, restoredTokens));
            importance[slotId] = Math.max(importance[slotId], reuseScore);
        } finally {
            lock.unlock();
        }
    }

    public SlotView[] snapshotSlots() {
        lock.lock();
        try {
            SlotView[] views = new SlotView[numSlots];
            for (int i = 0; i < numSlots; i++) {
                views[i] = new SlotView(i, busy[i], estimateTokens(cachedPrefix[i]),
                        importance[i], lastUsedMs[i], !cachedPrefix[i].isEmpty());
            }
            return views;
        } finally {
            lock.unlock();
        }
    }

    /** Fraction of slots that are currently processing a request (0.0–1.0). */
    public double utilization() {
        lock.lock();
        try {
            int cnt = 0;
            for (boolean b : busy) if (b) cnt++;
            return (double) cnt / numSlots;
        } finally {
            lock.unlock();
        }
    }

    public long evictions() {
        lock.lock();
        try {
            return evictions;
        } finally {
            lock.unlock();
        }
    }

    public double averageImportance() {
        lock.lock();
        try {
            double sum = 0;
            for (double value : importance) sum += value;
            return numSlots == 0 ? 0 : sum / numSlots;
        } finally {
            lock.unlock();
        }
    }

    public String evictionPolicyName() {
        return evictionPolicy.name().toLowerCase();
    }

    public void setEvictionPolicy(EvictionPolicy evictionPolicy) {
        this.evictionPolicy = evictionPolicy != null ? evictionPolicy : EvictionPolicy.WEIGHTED;
    }

    public void setTokenCountCache(TokenCountCache cache) {
        this.tokenCountCache = cache;
    }

    /** Estimates token count using the tokenizer if available, else chars/4. */
    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        TokenCountCache cache = this.tokenCountCache;
        if (cache != null) {
            return cache.countTokens(text);
        }
        return Math.max(1, (int) (text.length() / CHARS_PER_TOKEN));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static String truncate(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.length() <= PREFIX_CHARS ? s : s.substring(0, PREFIX_CHARS);
    }

    /** Number of characters shared at the start of a and b. */
    private static int commonPrefixLen(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int max = Math.min(a.length(), b.length());
        for (int i = 0; i < max; i++) {
            if (a.charAt(i) != b.charAt(i)) return i;
        }
        return max;
    }

    private double slotValue(int slot) {
        if (slot < 0) return Double.NEGATIVE_INFINITY;
        long ageMs = Math.max(0, System.currentTimeMillis() - lastUsedMs[slot]);
        double recencyPenalty = ageMs / 30_000.0;
        return importance[slot] - recencyPenalty;
    }

    /**
     * Exact 0/1 knapsack framing for eviction.
     *
     * We choose which cached slots to keep when one cold prompt needs space.
     * Each candidate slot has:
     *   value  = importance + reuse-frequency signal
     *   weight = approximate cached prompt footprint in tokens
     *
     * Capacity is the total non-busy footprint minus the smallest footprint,
     * forcing the DP to leave enough room for one eviction. The victim is the
     * non-busy slot not selected by the optimal keep set. For the current slot
     * counts this exact DP is tiny, but it gives a real implementation of the
     * objective instead of only using "knapsack" as vocabulary.
     */
    private int chooseKnapsackVictim(String incomingPrefix) {
        int[] slots = new int[numSlots];
        int count = 0;
        int totalWeight = 0;
        int minWeight = Integer.MAX_VALUE;
        int fallback = -1;

        for (int i = 0; i < numSlots; i++) {
            if (busy[i]) continue;
            slots[count++] = i;
            int weight = slotWeight(i);
            totalWeight += weight;
            minWeight = Math.min(minWeight, weight);
            if (fallback < 0 || slotValue(i) < slotValue(fallback)) {
                fallback = i;
            }
        }
        if (count <= 1) return fallback;

        int incomingWeight = estimateTokens(incomingPrefix);
        int capacity = Math.max(1, totalWeight - Math.max(minWeight, Math.min(incomingWeight, totalWeight)));
        int[][] dp = new int[count + 1][capacity + 1];
        boolean[][] take = new boolean[count + 1][capacity + 1];

        for (int i = 1; i <= count; i++) {
            int slot = slots[i - 1];
            int weight = slotWeight(slot);
            int value = slotValueInt(slot);
            for (int cap = 0; cap <= capacity; cap++) {
                dp[i][cap] = dp[i - 1][cap];
                if (weight <= cap) {
                    int candidate = dp[i - 1][cap - weight] + value;
                    if (candidate > dp[i][cap]) {
                        dp[i][cap] = candidate;
                        take[i][cap] = true;
                    }
                }
            }
        }

        boolean[] kept = new boolean[numSlots];
        int cap = capacity;
        for (int i = count; i >= 1; i--) {
            if (take[i][cap]) {
                int slot = slots[i - 1];
                kept[slot] = true;
                cap -= slotWeight(slot);
            }
        }

        int victim = -1;
        for (int i = 0; i < count; i++) {
            int slot = slots[i];
            if (!kept[slot] && (victim < 0 || slotValue(slot) < slotValue(victim))) {
                victim = slot;
            }
        }
        return victim >= 0 ? victim : fallback;
    }

    private int chooseLruVictim() {
        int victim = -1;
        for (int i = 0; i < numSlots; i++) {
            if (busy[i]) continue;
            if (victim < 0 || lastUsedMs[i] < lastUsedMs[victim]) victim = i;
        }
        return victim;
    }

    private int slotWeight(int slot) {
        return estimateTokens(cachedPrefix[slot]);
    }

    private int slotValueInt(int slot) {
        double value = importance[slot] + Math.log1p(reuseHits[slot]);
        return Math.max(1, (int) Math.round(value * 100.0));
    }

    /**
     * Carries the outcome of an {@link #assign} call.
     *
     * @param slotId                 llama.cpp slot to request (or -1 for "any")
     * @param estimatedCachedTokens  approximate tokens that will be served from
     *                               cache; the real count comes from llama.cpp
     *                               {@code tokens_cached} in the response
     */
    public record SlotAssignment(
            int slotId,
            int estimatedCachedTokens,
            boolean evicted,
            double slotImportance
    ) {}

    public record SlotView(
            int slotId,
            boolean busy,
            int cachedTokens,
            double slotImportance,
            long lastUsedMs,
            boolean hasCache
    ) {}

    public enum EvictionPolicy {
        WEIGHTED,
        KNAPSACK,
        LRU;

        public static EvictionPolicy from(String raw) {
            if (raw == null || raw.isBlank()) return WEIGHTED;
            for (EvictionPolicy policy : values()) {
                if (policy.name().equalsIgnoreCase(raw.trim())) return policy;
            }
            return WEIGHTED;
        }
    }
}
