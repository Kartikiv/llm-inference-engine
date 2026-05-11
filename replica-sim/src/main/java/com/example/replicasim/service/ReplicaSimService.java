package com.example.replicasim.service;

import com.example.replicasim.model.InferenceRequest;
import com.example.replicasim.model.InferenceResponse;
import com.example.replicasim.model.ReplicaStats;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Inference service backed by a llama.cpp server sidecar.
 *
 * Key contributions vs a plain HTTP-to-llama.cpp proxy:
 *
 *  1. KV-cache slot scheduling (KVSlotScheduler)
 *     Each request is assigned to the llama.cpp slot whose cached prefix best
 *     matches the incoming prompt. llama.cpp then skips prefill for those tokens,
 *     reporting the actual reuse count in {@code tokens_cached}. The scheduler
 *     implements LRU eviction and prefix-length ranking entirely in this service.
 *
 *  2. Real cache-hit measurement
 *     {@code tokens_cached} comes directly from llama.cpp — it is the number of
 *     prompt tokens whose K/V tensors were already in the slot's cache. This is
 *     a genuine hardware-level metric, not a hash-map guess.
 *
 *  3. Slot utilization reporting
 *     {@code slotUtilization} and {@code avgCachedTokens} are exposed on /stats
 *     so the router's StatsPoller can factor real cache pressure into routing
 *     decisions via the IntelligentStrategy scoring formula.
 *
 * llama.cpp server API used:
 *   POST /completion  — {prompt, n_predict, cache_prompt:true, id_slot, stream}
 *   Response fields:  content, tokens_predicted, tokens_cached, timings.*
 */
@Service
public class ReplicaSimService {

    private static final Logger log = LoggerFactory.getLogger(ReplicaSimService.class);

    private static final double EWM_ALPHA = 0.15;   // faster adaptation than 0.1

    // ── config ──────────────────────────────────────────────────────────────

    @Value("${replica.id:replica-0}")
    private String replicaId;

    @Value("${replica.llama-url:http://localhost:8080}")
    private String llamaUrl;

    @Value("${replica.llama-num-slots:4}")
    private int llamaNumSlots;

    @Value("${replica.kv-eviction-policy:weighted}")
    private String kvEvictionPolicy;

    @Value("${replica.max-queue-size:500}")
    private int maxQueueSize;

    @Value("${replica.max-concurrent-requests:8}")
    private int maxConcurrentRequests;

    // ── state ────────────────────────────────────────────────────────────────

    private HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();

    /** One permit per llama.cpp slot — prevents over-subscribing the server. */
    private Semaphore slotSemaphore;

    private KVSlotScheduler slotScheduler;
    private BlockingQueue<PendingRequest> requestQueue;
    private ExecutorService workerPool;

    /**
     * Minimum tokens_cached to count as a real cache hit.
     * The Qwen system-prompt prefix is ~20 tokens and is always present after the
     * first request to a slot. Requiring >30 ensures we only count requests where
     * actual user-prompt content was reused — not just the boilerplate header.
     */
    private static final int CACHE_HIT_THRESHOLD = 30;

    private final AtomicLong runningRequests = new AtomicLong(0);
    private final AtomicLong totalProcessed  = new AtomicLong(0);
    private final LongAdder  cacheHits       = new LongAdder();
    private final LongAdder  cacheMisses     = new LongAdder();

    // EWM latency and cache-quality stats
    private volatile double ewmPrefillMs     = 2000.0;
    private volatile double ewmDecodeMs      = 30.0;
    private volatile double ewmCachedTokens  = 0.0;   // avg tokens reused per request
    private volatile double ewmTimeToFirstTokenMs = 2000.0;

    /** Real KV cache fill from llama.cpp /slots endpoint, or -1 if unavailable. */
    private volatile double realKvCachePercent = -1.0;

    // ── lifecycle ────────────────────────────────────────────────────────────

    @PostConstruct
    public void init() {
        if (llamaUrl == null || llamaUrl.isBlank()) {
            throw new IllegalStateException("replica.llama-url must be set (LLAMA_URL env var)");
        }

        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();

        slotSemaphore  = new Semaphore(llamaNumSlots);
        slotScheduler  = new KVSlotScheduler(llamaNumSlots,
                KVSlotScheduler.EvictionPolicy.from(kvEvictionPolicy));
        slotScheduler.setTokenCountCache(new TokenCountCache(httpClient, llamaUrl));
        requestQueue   = new ArrayBlockingQueue<>(maxQueueSize);

        workerPool = Executors.newFixedThreadPool(
                maxConcurrentRequests,
                Thread.ofVirtual().name("replica-worker-", 0).factory());

        for (int i = 0; i < maxConcurrentRequests; i++) {
            workerPool.submit(this::workerLoop);
        }

        // Background thread to poll llama.cpp /slots for real KV cache occupancy.
        Thread.ofVirtual().name("kv-cache-poller").start(this::kvCachePollLoop);

        log.info("ReplicaSimService started: id={} llamaUrl={} slots={}",
                replicaId, llamaUrl, llamaNumSlots);
    }

    @PreDestroy
    public void shutdown() {
        workerPool.shutdownNow();
    }

    // ── public API ───────────────────────────────────────────────────────────

    /** Non-streaming path — blocks until llama.cpp finishes. */
    public InferenceResponse process(InferenceRequest request) throws Exception {
        CompletableFuture<InferenceResponse> future = new CompletableFuture<>();
        if (!requestQueue.offer(new PendingRequest(request, future, System.currentTimeMillis()),
                50, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("Queue full — try again later");
        }
        return future.get(120, TimeUnit.SECONDS);
    }

    /** Streaming path — emits SSE tokens directly to the ResponseBodyEmitter. */
    public void streamWithLlama(InferenceRequest req, ResponseBodyEmitter emitter)
            throws Exception {
        KVSlotScheduler.SlotAssignment slot = slotScheduler.assign(req.prompt());
        runningRequests.incrementAndGet();
        slotSemaphore.acquire();
        try {
            callLlamaStream(req, slot, emitter);
        } finally {
            slotSemaphore.release();
            runningRequests.decrementAndGet();
        }
    }

    /**
     * Polls llama.cpp /slots endpoint every 500ms to get real KV cache fill.
     * Falls back to -1 if endpoint is unavailable.
     */
    private void kvCachePollLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(llamaUrl + "/slots"))
                        .timeout(Duration.ofSeconds(2))
                        .GET().build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode slots = mapper.readTree(resp.body());
                    long totalCached = 0;
                    long totalCtx = 0;
                    for (JsonNode slot : slots) {
                        totalCached += slot.path("n_past").asLong(0);
                        totalCtx += slot.path("n_ctx").asLong(1);
                    }
                    realKvCachePercent = totalCtx > 0 ? (double) totalCached / totalCtx : 0.0;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                // Endpoint unavailable — keep using fallback
                realKvCachePercent = -1.0;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    public ReplicaStats getStats() {
        // Synthetic proxy for compute memory pressure (not real GPU memory).
        // Derived from slot utilization and running request count.
        double memPressure = Math.min(0.95,
                0.25 + slotScheduler.utilization() * 0.5 + runningRequests.get() * 0.02);
        // Use real KV cache fill from /slots if available; fall back to slot utilization.
        double kvCache = realKvCachePercent >= 0 ? realKvCachePercent : slotScheduler.utilization();
        return new ReplicaStats(
                replicaId,
                requestQueue.size(),
                (int) runningRequests.get(),
                kvCache,
                ewmPrefillMs,
                ewmDecodeMs,
                memPressure,
                totalProcessed.get(),
                cacheHits.sum(),
                cacheMisses.sum(),
                ewmCachedTokens,
                slotScheduler.utilization(),
                slotScheduler.evictions(),
                slotScheduler.averageImportance(),
                ewmTimeToFirstTokenMs,
                slotScheduler.evictionPolicyName()
        );
    }

    // ── worker loop (non-streaming) ──────────────────────────────────────────

    private void workerLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                PendingRequest pending = requestQueue.poll(200, TimeUnit.MILLISECONDS);
                if (pending == null) continue;
                processRequest(pending);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("Worker error: {}", e.getMessage(), e);
            }
        }
    }

    private void processRequest(PendingRequest pending) {
        runningRequests.incrementAndGet();
        long startNs = System.nanoTime();
        KVSlotScheduler.SlotAssignment slot = slotScheduler.assign(pending.request().prompt());
        try {
            slotSemaphore.acquire();
            try {
                InferenceResponse resp = callLlamaBlocking(pending.request(), slot, startNs,
                        Math.max(0, System.currentTimeMillis() - pending.enqueuedMs()));
                pending.future().complete(resp);
            } finally {
                slotSemaphore.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.future().completeExceptionally(e);
        } catch (Exception e) {
            slotScheduler.release(slot.slotId(), pending.request().prompt(), 0);
            pending.future().completeExceptionally(e);
        } finally {
            runningRequests.decrementAndGet();
        }
    }

    // ── llama.cpp blocking call ──────────────────────────────────────────────

    private InferenceResponse callLlamaBlocking(InferenceRequest req,
                                                 KVSlotScheduler.SlotAssignment slot,
                                                 long startNs,
                                                 double queueWaitMs) throws Exception {
        String body = buildRequestBody(req, slot.slotId(), false);
        HttpRequest httpReq = HttpRequest.newBuilder()
                .uri(URI.create(llamaUrl + "/completion"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(120))
                .build();

        HttpResponse<String> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());

        if (resp.statusCode() != 200) {
            throw new RuntimeException("llama.cpp returned HTTP " + resp.statusCode());
        }

        JsonNode node = mapper.readTree(resp.body());
        return parseBlockingResponse(req, node, slot, startNs, queueWaitMs);
    }

    private InferenceResponse parseBlockingResponse(InferenceRequest req, JsonNode node,
                                                     KVSlotScheduler.SlotAssignment slot,
                                                     long startNs,
                                                     double queueWaitMs) {
        String text         = node.path("content").asText("");
        int    outputTokens = node.path("tokens_predicted").asInt(0);
        int    cachedTokens = node.path("tokens_cached").asInt(0);
        boolean cacheHit    = cachedTokens > CACHE_HIT_THRESHOLD;

        JsonNode timings    = node.path("timings");
        double prefillMs    = timings.path("prompt_ms").asDouble(0);
        double decodeMs     = timings.path("predicted_ms").asDouble(0);
        double totalMs      = (System.nanoTime() - startNs) / 1_000_000.0;
        double ttftMs       = prefillMs > 0 ? queueWaitMs + prefillMs : totalMs;

        updateStats(prefillMs, decodeMs, outputTokens, cachedTokens, cacheHit, ttftMs);
        slotScheduler.release(slot.slotId(), req.prompt(), cachedTokens);

        log.debug("Completed slot={} cachedTokens={} prefillMs={:.0f} decodeMs={:.0f}",
                slot.slotId(), cachedTokens, prefillMs, decodeMs);

        return new InferenceResponse(req.requestId(), text, outputTokens,
                replicaId, req.strategy(), 0.0, totalMs, false, cacheHit,
                ttftMs, queueWaitMs, cachedTokens, slot.evicted(), slot.slotImportance());
    }

    // ── llama.cpp streaming call ─────────────────────────────────────────────

    private void callLlamaStream(InferenceRequest req,
                                  KVSlotScheduler.SlotAssignment slot,
                                  ResponseBodyEmitter emitter) throws Exception {
        String body = buildRequestBody(req, slot.slotId(), true);
        HttpRequest httpReq = HttpRequest.newBuilder()
                .uri(URI.create(llamaUrl + "/completion"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(120))
                .build();

        long startNs = System.nanoTime();
        long firstTokenNs = 0;

        HttpResponse<InputStream> resp = httpClient.send(httpReq,
                HttpResponse.BodyHandlers.ofInputStream());

        if (resp.statusCode() != 200) {
            throw new RuntimeException("llama.cpp returned HTTP " + resp.statusCode());
        }

        int outputTokens = 0;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resp.body(), java.nio.charset.StandardCharsets.UTF_8), 512)) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                // llama.cpp streams: data: {...}  — strip the "data: " prefix if present
                String json = line.startsWith("data:") ? line.substring(5).strip() : line;
                if (json.isBlank()) continue;

                JsonNode chunk = mapper.readTree(json);
                boolean done  = chunk.path("stop").asBoolean(false);
                String  token = chunk.path("content").asText("");

                if (!done) {
                    if (!token.isEmpty()) {
                        if (firstTokenNs == 0) firstTokenNs = System.nanoTime();
                        outputTokens++;
                        emitter.send("data: " + mapper.writeValueAsString(
                                Map.of("token", token, "done", false)) + "\n\n");
                    }
                } else {
                    // Final chunk — contains timing and cache stats
                    int    cachedTokens = chunk.path("tokens_cached").asInt(0);
                    boolean cacheHit    = cachedTokens > CACHE_HIT_THRESHOLD;
                    double prefillMs    = chunk.path("timings").path("prompt_ms").asDouble(0);
                    double decodeMs     = chunk.path("timings").path("predicted_ms").asDouble(0);
                    double totalMs      = (System.nanoTime() - startNs) / 1_000_000.0;
                    double ttftMs       = firstTokenNs > 0
                            ? (firstTokenNs - startNs) / 1_000_000.0
                            : (prefillMs > 0 ? prefillMs : totalMs);

                    updateStats(prefillMs, decodeMs, outputTokens, cachedTokens, cacheHit, ttftMs);
                    slotScheduler.release(slot.slotId(), req.prompt(), cachedTokens);

                    log.debug("Stream done slot={} cachedTokens={} totalMs={:.0f}",
                            slot.slotId(), cachedTokens, totalMs);

                    Map<String, Object> doneEvent = new java.util.LinkedHashMap<>();
                    doneEvent.put("token", "");
                    doneEvent.put("done", true);
                    doneEvent.put("requestId", req.requestId() != null ? req.requestId() : "");
                    doneEvent.put("replicaId", replicaId);
                    doneEvent.put("outputTokens", outputTokens);
                    doneEvent.put("cachedTokens", cachedTokens);
                    doneEvent.put("timeToFirstTokenMs", ttftMs);
                    doneEvent.put("kvEvicted", slot.evicted());
                    doneEvent.put("slotImportance", slot.slotImportance());
                    doneEvent.put("totalLatencyMs", totalMs);
                    doneEvent.put("cacheHit", cacheHit);
                    emitter.send("data: " + mapper.writeValueAsString(doneEvent) + "\n\n");
                    emitter.complete();
                    return;
                }
            }
        } catch (Exception e) {
            slotScheduler.release(slot.slotId(), req.prompt(), 0);
            throw e;
        }
        slotScheduler.release(slot.slotId(), req.prompt(), 0);
        emitter.complete();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private String buildRequestBody(InferenceRequest req, int slotId, boolean stream)
            throws Exception {
        String userText = req.prompt() != null ? req.prompt() : "";
        // If the client already built the full chat template (multi-turn history),
        // pass it through as-is. Otherwise wrap a bare prompt for single-turn use.
        String formatted = userText.contains("<|im_start|>")
                ? userText
                : "<|im_start|>system\nYou are a helpful assistant.<|im_end|>\n"
                + "<|im_start|>user\n" + userText + "<|im_end|>\n"
                + "<|im_start|>assistant\n";
        Map<String, Object> body = new HashMap<>();
        body.put("prompt",       formatted);
        body.put("n_predict",    req.maxOutputTokens() > 0 ? req.maxOutputTokens() : 128);
        body.put("cache_prompt", true);
        body.put("id_slot",      slotId);
        body.put("stream",       stream);
        body.put("temperature",  0.7);
        body.put("stop",         new String[]{"<|im_end|>", "</s>"});
        return mapper.writeValueAsString(body);
    }

    private void updateStats(double prefillMs, double decodeMs, int outputTokens,
                              int cachedTokens, boolean cacheHit, double timeToFirstTokenMs) {
        ewmPrefillMs    = EWM_ALPHA * prefillMs    + (1 - EWM_ALPHA) * ewmPrefillMs;
        ewmDecodeMs     = EWM_ALPHA * (outputTokens > 0 ? decodeMs / outputTokens : decodeMs)
                        + (1 - EWM_ALPHA) * ewmDecodeMs;
        ewmCachedTokens = EWM_ALPHA * cachedTokens + (1 - EWM_ALPHA) * ewmCachedTokens;
        ewmTimeToFirstTokenMs = EWM_ALPHA * timeToFirstTokenMs
                + (1 - EWM_ALPHA) * ewmTimeToFirstTokenMs;
        if (cacheHit) { cacheHits.increment(); } else { cacheMisses.increment(); }
        totalProcessed.incrementAndGet();
    }

    /**
     * Clears the KV cache on every llama.cpp slot and resets cumulative hit/miss
     * counters.  Called by the admin /reset/cache endpoint so operators can start
     * a fresh load test without leftover prefix-cache state.
     */
    public void clearCache() {
        clearCache(kvEvictionPolicy);
    }

    public void clearCache(String policy) {
        if (policy != null && !policy.isBlank()) {
            kvEvictionPolicy = policy;
        }
        // Reset stats counters
        cacheHits.reset();
        cacheMisses.reset();
        ewmCachedTokens = 0.0;
        ewmTimeToFirstTokenMs = 2000.0;

        // Tell llama.cpp to erase each slot's KV cache
        for (int slotId = 0; slotId < llamaNumSlots; slotId++) {
            final int sid = slotId;
            try {
                String body = mapper.writeValueAsString(Map.of("action", "erase"));
                var req = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(llamaUrl + "/slots/" + sid))
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                        .timeout(Duration.ofSeconds(3))
                        .build();
                httpClient.send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
                log.info("Cleared KV cache on slot {}", sid);
            } catch (Exception e) {
                log.warn("Could not clear KV cache for slot {}: {}", sid, e.getMessage());
            }
        }

        // Reset the in-memory slot scheduler too
        slotScheduler = new KVSlotScheduler(llamaNumSlots,
                KVSlotScheduler.EvictionPolicy.from(kvEvictionPolicy));
        log.info("Cache reset complete for replica {}", replicaId);
    }

    private record PendingRequest(
            InferenceRequest request,
            CompletableFuture<InferenceResponse> future,
            long enqueuedMs
    ) {}
}
