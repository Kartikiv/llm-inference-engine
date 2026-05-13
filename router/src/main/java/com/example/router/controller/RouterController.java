package com.example.router.controller;

import com.example.router.admission.AdmissionController;
import com.example.router.exception.RouterException;
import com.example.router.kafka.JobStore;
import com.example.router.kafka.KafkaRoutingGateway;
import com.example.router.metrics.RouterMetrics;
import com.example.router.model.InferenceRequest;
import com.example.router.model.InferenceResponse;
import com.example.router.proxy.RequestHedger;
import com.example.router.replica.ReplicaRegistry;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@RestController
@RequestMapping("/v1")
public class RouterController {

    private static final Logger log = LoggerFactory.getLogger(RouterController.class);

    private final AdmissionController admission;
    private final RoutingEngine routingEngine;
    private final RequestHedger hedger;
    private final ReplicaRegistry registry;
    private final RouterMetrics metrics;
    private final Optional<KafkaRoutingGateway> kafkaGateway;
    private final Optional<JobStore> jobStore;
    private final com.example.router.proxy.AsyncProxyClient proxyClient;

    public RouterController(AdmissionController admission, RoutingEngine routingEngine,
                            RequestHedger hedger, ReplicaRegistry registry, RouterMetrics metrics,
                            Optional<KafkaRoutingGateway> kafkaGateway,
                            Optional<JobStore> jobStore,
                            com.example.router.proxy.AsyncProxyClient proxyClient) {
        this.admission    = admission;
        this.routingEngine = routingEngine;
        this.hedger       = hedger;
        this.registry     = registry;
        this.metrics      = metrics;
        this.kafkaGateway = kafkaGateway;
        this.jobStore     = jobStore;
        this.proxyClient  = proxyClient;
    }

    // ── POST /v1/generate ────────────────────────────────────────────────────

    /**
     * Non-streaming inference.
     *
     * Kafka path (router.kafka.enabled=true):
     *   Returns 202 Accepted immediately with a jobId.
     *   The replica processes asynchronously; the client polls GET /v1/jobs/{jobId}.
     *   Kafka acts as a true durable work queue — requests buffer here when all
     *   replicas are saturated rather than being rejected with 503.
     *
     * HTTP path (kafka disabled):
     *   Routes directly to the best replica with hedging, blocks until done.
     */
    @PostMapping("/generate")
    public ResponseEntity<?> generate(
            @RequestBody InferenceRequest raw,
            @RequestHeader(value = "X-Forwarded-For", required = false) String xForwardedFor,
            @RequestHeader(value = "X-Real-IP",       required = false) String xRealIp
    ) {
        long startNs  = System.nanoTime();
        String reqId  = raw.requestId() != null && !raw.requestId().isBlank()
                ? raw.requestId() : UUID.randomUUID().toString();
        InferenceRequest request = new InferenceRequest(
                reqId, raw.prompt(), raw.promptTokens(), raw.maxOutputTokens(), raw.strategy());

        String clientIp = xRealIp != null ? xRealIp : (xForwardedFor != null ? xForwardedFor : "local");
        MDC.put("requestId", reqId);
        MDC.put("clientIp",  clientIp);

        try {
            admission.check(clientIp);

            // ── Kafka async path ─────────────────────────────────────────────
            if (kafkaGateway.isPresent() && jobStore.isPresent()) {
                // 1. Register the job BEFORE publishing — no lost-race window
                jobStore.get().create(reqId);
                // 2. Route and publish — returns immediately
                kafkaGateway.get().publish(request);
                log.info("Kafka queued requestId={}", reqId);
                return ResponseEntity.accepted()
                        .header("Location", "/v1/jobs/" + reqId)
                        .body(Map.of("jobId", reqId, "status", "queued",
                                     "pollUrl", "/v1/jobs/" + reqId));
            }

            // ── Sync HTTP path ───────────────────────────────────────────────
            long routingStart = System.nanoTime();
            ReplicaState replica = routingEngine.selectReplica(request);
            double routingMs    = (System.nanoTime() - routingStart) / 1_000_000.0;
            String strategy     = request.strategy() != null ? request.strategy() : "intelligent";

            try {
                metrics.recordRoutingDecision(strategy, routingMs);
                MDC.put("replicaId", replica.getId());
                MDC.put("strategy",  strategy);
                log.info("Routing requestId={} → replica={} strategy={} routingMs={:.3f}",
                        reqId, replica.getId(), strategy, routingMs);

                InferenceResponse response = hedger.forward(replica, request, routingMs);
                metrics.recordRequest(request, response, startNs);
                log.info("Completed requestId={} replica={} totalMs={:.1f} hedged={}",
                        reqId, response.replicaId(), response.totalLatencyMs(), response.hedged());
                return ResponseEntity.ok(response);
            } finally {
                replica.decrementActive();
            }

        } catch (RouterException.SystemOverloadedException e) {
            metrics.recordAdmissionRejectedOverload();
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header("Retry-After", "5").body(null);
        } catch (RouterException.RateLimitExceededException e) {
            metrics.recordAdmissionRejectedRateLimit();
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", "1").body(null);
        } catch (RouterException e) {
            metrics.recordError(e.getStatus().name(), request.strategy());
            return ResponseEntity.status(e.getStatus()).build();
        } catch (Exception e) {
            metrics.recordError("internal", request.strategy());
            log.error("Unexpected error requestId={}: {}", reqId, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        } finally {
            MDC.clear();
        }
    }

    // ── GET /v1/jobs/{jobId} ─────────────────────────────────────────────────

    /**
     * Long-poll for an async job result.
     *
     * The virtual thread blocks here cheaply until:
     *   - The replica publishes its response on llm-responses  → 200 with result
     *   - {@code waitSec} elapses without a response           → 202 still processing
     *   - The job is unknown / expired                         → 404
     *
     * Clients should retry with the same URL on 202.  A result is kept for 5
     * minutes after completion so late polls still get the answer.
     */
    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<?> pollJob(
            @PathVariable String jobId,
            @RequestParam(defaultValue = "29") int waitSec
    ) {
        if (jobStore.isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "Kafka path not enabled"));
        }
        CompletableFuture<InferenceResponse> future = jobStore.get().get(jobId);
        if (future == null) {
            return ResponseEntity.notFound().build();
        }
        if (future.isDone() && !future.isCompletedExceptionally()) {
            try { return ResponseEntity.ok(future.get()); }
            catch (Exception e) {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
            }
        }
        // Block the virtual thread — no OS thread held
        try {
            InferenceResponse result = future.get(waitSec, TimeUnit.SECONDS);
            return ResponseEntity.ok(result);
        } catch (TimeoutException e) {
            return ResponseEntity.accepted()
                    .body(Map.of("jobId", jobId, "status", "processing",
                                 "pollUrl", "/v1/jobs/" + jobId));
        } catch (Exception e) {
            log.error("Job {} failed: {}", jobId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("jobId", jobId, "status", "failed"));
        }
    }

    // ── POST /v1/generate/stream ─────────────────────────────────────────────

    /**
     * Streaming endpoint — SSE tokens delivered to the client as generated.
     * Always uses the direct HTTP path; Kafka is not applicable to streaming
     * because the client needs a live connection to receive tokens in real time.
     */
    @PostMapping(value = "/generate/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> stream(
            @RequestBody InferenceRequest raw,
            @RequestHeader(value = "X-Forwarded-For", required = false) String xForwardedFor,
            @RequestHeader(value = "X-Real-IP",       required = false) String xRealIp
    ) {
        String reqId    = raw.requestId() != null && !raw.requestId().isBlank()
                ? raw.requestId() : UUID.randomUUID().toString();
        String strategy = raw.strategy() != null && !raw.strategy().isBlank()
                ? raw.strategy() : "cache-affinity";
        InferenceRequest request = new InferenceRequest(
                reqId, raw.prompt(), raw.promptTokens(), raw.maxOutputTokens(), strategy);

        try {
            admission.check(xRealIp != null ? xRealIp : "local");
            ReplicaState replica = routingEngine.selectReplica(request);
            log.info("Stream requestId={} → replica={} strategy={}", reqId, replica.getId(), strategy);

            StreamingResponseBody body = out -> {
                try {
                    proxyClient.streamForward(replica, request, out, true);
                } catch (Exception e) {
                    throw new java.io.IOException(e);
                } finally {
                    replica.decrementActive();
                }
            };
            return ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .header("X-Accel-Buffering", "no")
                    .header("Cache-Control", "no-cache")
                    .body(body);

        } catch (RouterException.SystemOverloadedException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        } catch (Exception e) {
            log.error("Stream error requestId={}: {}", reqId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    // ── GET /v1/health ───────────────────────────────────────────────────────

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        long healthy = registry.getHealthyReplicas().size();
        long total   = registry.getAllReplicas().size();
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("status",          healthy > 0 ? "UP" : "WAITING_FOR_REPLICAS");
        body.put("healthyReplicas", healthy);
        body.put("totalReplicas",   total);
        body.put("kafkaEnabled",    kafkaGateway.isPresent());
        body.put("pendingJobs",     jobStore.map(JobStore::pendingCount).orElse(0));
        return ResponseEntity.ok(body);
    }

    // ── GET /v1/replicas ─────────────────────────────────────────────────────

    @GetMapping("/replicas")
    public ResponseEntity<List<Map<String, Object>>> replicas() {
        List<Map<String, Object>> info = registry.getAllReplicas().stream()
                .map(r -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("id",                r.getId());
                    m.put("url",               r.getBaseUrl());
                    m.put("healthy",           r.isHealthy());
                    m.put("draining",          r.isDraining());
                    m.put("queueDepth",        r.getQueueDepth());
                    m.put("runningRequests",   r.getRunningRequests());
                    m.put("activeRequests",    r.getActiveRequests().get());
                    m.put("totalForwarded",    r.getTotalForwarded());
                    m.put("ewmPrefillMs",      r.getEwmPrefillMs());
                    m.put("ewmDecodeMs",       r.getEwmDecodeMs());
                    m.put("kvCacheUsedPercent",r.getKvCacheUsedPercent());
                    m.put("computeMemUsedPercent", r.getComputeMemUsedPercent());
                    m.put("cacheHits",         r.getCacheHits());
                    m.put("cacheMisses",       r.getCacheMisses());
                    m.put("avgCachedTokens",   r.getAvgCachedTokens());
                    m.put("slotUtilization",   r.getSlotUtilization());
                    m.put("kvEvictions",       r.getKvEvictions());
                    m.put("avgSlotImportance", r.getAvgSlotImportance());
                    m.put("ewmTimeToFirstTokenMs", r.getEwmTimeToFirstTokenMs());
                    m.put("kvEvictionPolicy",  r.getKvEvictionPolicy());
                    m.put("backend",           r.getBackend());
                    m.put("kvTransferEnabled", r.isKvTransferEnabled());
                    m.put("kvTransferBackend", r.getKvTransferBackend());
                    m.put("kvTransferRole",    r.getKvTransferRole());
                    m.put("prefixCacheHitRate", r.getPrefixCacheHitRate());
                    m.put("cpuUsagePercent",   r.getCpuUsagePercent());
                    m.put("totalProcessed",    r.getTotalProcessed());
                    m.put("consecutiveFailures", r.getConsecutiveFailures());
                    m.put("lastPollMs",        r.getLastPollMs());
                    return m;
                })
                .toList();
        return ResponseEntity.ok(info);
    }
}
