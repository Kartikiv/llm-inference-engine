package com.example.router.proxy;

import com.example.router.exception.RouterException;
import com.example.router.metrics.RouterMetrics;
import com.example.router.model.InferenceRequest;
import com.example.router.model.InferenceResponse;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Request hedging: if the primary replica hasn't responded within
 * (ewmPrefillMs × multiplier) ms, fire a duplicate to the second-best
 * replica and return whichever answers first.
 *
 * Cost: ~5% extra load on the cluster in exchange for dramatically reduced
 * tail latency (P99 → ~P95 of the faster replica).
 *
 * Implementation uses virtual-thread-friendly blocking (CompletableFuture.get
 * with timeout) — no OS thread is held during the wait.
 */
@Component
public class RequestHedger {

    private static final Logger log = LoggerFactory.getLogger(RequestHedger.class);

    private final AsyncProxyClient proxyClient;
    private final RoutingEngine routingEngine;
    private final RouterMetrics metrics;
    private final boolean hedgingEnabled;
    private final double hedgeMultiplier;
    private final long requestTimeoutMs;

    public RequestHedger(
            AsyncProxyClient proxyClient,
            RoutingEngine routingEngine,
            RouterMetrics metrics,
            @Value("${router.hedging.enabled:true}") boolean hedgingEnabled,
            @Value("${router.hedging.multiplier:1.5}") double hedgeMultiplier,
            @Value("${router.request-timeout-ms:30000}") long requestTimeoutMs
    ) {
        this.proxyClient = proxyClient;
        this.routingEngine = routingEngine;
        this.metrics = metrics;
        this.hedgingEnabled = hedgingEnabled;
        this.hedgeMultiplier = hedgeMultiplier;
        this.requestTimeoutMs = requestTimeoutMs;
    }

    /**
     * Forwards the request with optional hedging.
     * Called from a virtual thread — the blocking get() is cheap.
     */
    public InferenceResponse forward(ReplicaState primary, InferenceRequest request,
                                     double routingDecisionMs) {
        double predictedMs = estimatePredictedMs(primary, request);
        // selfManaged=true: RouterController already incremented primary's activeRequests
        CompletableFuture<InferenceResponse> primaryFuture =
                proxyClient.forwardAsync(primary, request, predictedMs, true);

        if (!hedgingEnabled) {
            return awaitWithTimeout(primaryFuture, requestTimeoutMs, primary.getId());
        }

        // Wait for hedge window
        long hedgeDelayMs = Math.max(10, (long) (primary.getEwmPrefillMs() * hedgeMultiplier));
        try {
            InferenceResponse response = primaryFuture.get(hedgeDelayMs, TimeUnit.MILLISECONDS);
            metrics.recordNoHedge(primary.getId(), request.strategy());
            return withRoutingMeta(response, primary.getId(), false, routingDecisionMs);
        } catch (TimeoutException ignored) {
            // Primary is slow — fire hedge
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RouterException.ReplicaUnavailableException) {
                // Circuit is open on primary — skip directly to secondary
                log.debug("Primary {} circuit open, falling back to secondary", primary.getId());
            } else {
                throw new RuntimeException("Primary request failed", e);
            }
        } catch (Exception e) {
            throw new RuntimeException("Primary request failed", e);
        }

        // Fire secondary
        ReplicaState secondary = routingEngine.selectSecondary(primary, request);
        log.debug("Hedging request {} to secondary replica {}", request.requestId(), secondary.getId());
        metrics.recordHedge(primary.getId(), secondary.getId(), request.strategy());

        CompletableFuture<InferenceResponse> secondaryFuture =
                proxyClient.forwardAsync(secondary, request, predictedMs);

        // Tag each future with its source replica so we know which actually won the race.
        CompletableFuture<InferenceResponse> taggedPrimary = primaryFuture.thenApply(
                resp -> withRoutingMeta(resp, primary.getId(), true, routingDecisionMs));
        CompletableFuture<InferenceResponse> taggedSecondary = secondaryFuture.thenApply(
                resp -> withRoutingMeta(resp, secondary.getId(), true, routingDecisionMs));

        // Return whichever finishes first — winner's replicaId is already set correctly.
        CompletableFuture<InferenceResponse> race = taggedPrimary.applyToEither(
                taggedSecondary, resp -> resp);

        InferenceResponse result = awaitWithTimeout(race, requestTimeoutMs, primary.getId());

        // Cancel the loser (best-effort)
        primaryFuture.cancel(true);
        secondaryFuture.cancel(true);

        return result;
    }

    private InferenceResponse awaitWithTimeout(CompletableFuture<InferenceResponse> future,
                                                long timeoutMs, String replicaId) {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new com.example.router.exception.RouterException.RequestTimeoutException(replicaId);
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new RuntimeException("Request failed: " + cause.getMessage(), cause);
        }
    }

    private InferenceResponse withRoutingMeta(InferenceResponse r, String replicaId,
                                               boolean hedged, double routingDecisionMs) {
        return new InferenceResponse(
                r.requestId(),
                r.generatedText(),
                r.outputTokens(),
                replicaId,
                r.strategyUsed(),
                routingDecisionMs,
                r.totalLatencyMs(),
                hedged,
                r.cacheHit(),
                r.timeToFirstTokenMs(),
                r.queueWaitMs(),
                r.cachedTokens(),
                r.kvEvicted(),
                r.slotImportance()
        );
    }

    private double estimatePredictedMs(ReplicaState r, InferenceRequest req) {
        return r.getEwmPrefillMs()
                + r.getEwmDecodeMs() * req.maxOutputTokens()
                + r.getQueueDepth() * 90.0;
    }
}
