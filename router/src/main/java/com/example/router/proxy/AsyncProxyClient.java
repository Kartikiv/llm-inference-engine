package com.example.router.proxy;

import com.example.router.exception.RouterException;
import com.example.router.model.InferenceRequest;
import com.example.router.model.InferenceResponse;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.AdaptiveWeightTuner;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Forwards a single inference request to a replica using Java's built-in
 * async HTTP client (HTTP/2, internal connection pool).
 * Each replica has its own Resilience4j CircuitBreaker.
 */
@Component
public class AsyncProxyClient {

    private static final Logger log = LoggerFactory.getLogger(AsyncProxyClient.class);

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final AdaptiveWeightTuner weightTuner;
    private final long requestTimeoutMs;

    private final ConcurrentHashMap<String, CircuitBreaker> circuitBreakers = new ConcurrentHashMap<>();
    private final CircuitBreakerRegistry cbRegistry;

    public AsyncProxyClient(
            HttpClient httpClient,
            AdaptiveWeightTuner weightTuner,
            @Value("${router.request-timeout-ms:30000}") long requestTimeoutMs,
            @Value("${router.circuit-breaker.failure-rate-threshold:50}") int failureRate,
            @Value("${router.circuit-breaker.wait-duration-in-open-state-seconds:30}") int waitSecs,
            @Value("${router.circuit-breaker.sliding-window-size:10}") int windowSize
    ) {
        this.httpClient = httpClient;
        this.objectMapper = new ObjectMapper();
        this.weightTuner = weightTuner;
        this.requestTimeoutMs = requestTimeoutMs;

        CircuitBreakerConfig cbConfig = CircuitBreakerConfig.custom()
                .failureRateThreshold(failureRate)
                .waitDurationInOpenState(Duration.ofSeconds(waitSecs))
                .slidingWindowSize(windowSize)
                .permittedNumberOfCallsInHalfOpenState(3)
                .build();
        this.cbRegistry = CircuitBreakerRegistry.of(cbConfig);
    }

    /**
     * Returns a CompletableFuture that resolves to the replica's InferenceResponse
     * or fails with RouterException if the circuit is open or the request times out.
     *
     * @param selfManaged when true, the caller has already called incrementActive() and
     *                    is responsible for calling decrementActive() — this method
     *                    will not touch activeRequests. Use false for the secondary
     *                    hedge path where the proxy manages its own count.
     */
    public CompletableFuture<InferenceResponse> forwardAsync(ReplicaState replica,
                                                              InferenceRequest request,
                                                              double predictedLatencyMs,
                                                              boolean selfManaged) {
        CircuitBreaker cb = circuitBreakers.computeIfAbsent(
                replica.getId(), id -> cbRegistry.circuitBreaker(id));

        if (!cb.tryAcquirePermission()) {
            return CompletableFuture.failedFuture(
                    new RouterException.ReplicaUnavailableException(replica.getId()));
        }

        long start = System.nanoTime();
        if (!selfManaged) {
            replica.incrementActive();
        }

        return sendRequest(replica, request)
                .whenComplete((resp, ex) -> {
                    if (!selfManaged) {
                        replica.decrementActive();
                    }
                    long durationNs = System.nanoTime() - start;
                    if (ex != null) {
                        // CancellationException = hedged request cancelled because primary won.
                        // Don't penalise the circuit breaker for a deliberate cancellation.
                        if (!(ex instanceof java.util.concurrent.CancellationException)) {
                            cb.onError(durationNs, java.util.concurrent.TimeUnit.NANOSECONDS, ex);
                        }
                        log.warn("Replica {} request failed: {}", replica.getId(), ex.getMessage());
                    } else {
                        cb.onSuccess(durationNs, java.util.concurrent.TimeUnit.NANOSECONDS);
                        double actualMs = durationNs / 1_000_000.0;
                        weightTuner.recordObservation(predictedLatencyMs, actualMs);
                    }
                });
    }

    /** Convenience overload — manages activeRequests internally (legacy / secondary hedge path). */
    public CompletableFuture<InferenceResponse> forwardAsync(ReplicaState replica,
                                                              InferenceRequest request,
                                                              double predictedLatencyMs) {
        return forwardAsync(replica, request, predictedLatencyMs, false);
    }

    /** Returns the CircuitBreaker for a given replica (for metrics). Created lazily. */
    public CircuitBreaker getCircuitBreaker(String replicaId) {
        return circuitBreakers.computeIfAbsent(replicaId, id -> cbRegistry.circuitBreaker(id));
    }

    /**
     * Streams the replica's SSE response directly into the provided OutputStream.
     * The router calls this from a virtual thread; the bytes flow replica → router → client.
     *
     * @param selfManaged when true, caller already called incrementActive() — this
     *                    method only calls decrementActive() in finally.
     */
    public void streamForward(ReplicaState replica, InferenceRequest request, OutputStream out,
                               boolean selfManaged)
            throws Exception {
        String body = objectMapper.writeValueAsString(request);
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(replica.getBaseUrl() + "/generate/stream"))
                .header("Content-Type", "application/json")
                .header("X-Request-Id", request.requestId())
                .timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        if (!selfManaged) {
            replica.incrementActive();
        }
        try {
            HttpResponse<InputStream> resp = httpClient.send(httpRequest,
                    HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() >= 500) {
                throw new RuntimeException("Replica returned HTTP " + resp.statusCode());
            }
            // 512-byte buffer — small enough to not hold a token chunk across a read()
            // call, large enough to avoid per-byte syscall overhead.
            var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(resp.body(), java.nio.charset.StandardCharsets.UTF_8), 512);
            String line;
            while ((line = reader.readLine()) != null) {
                out.write((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                // Flush after every SSE event line and after the blank separator so
                // each token reaches the browser the moment it is generated.
                if (line.startsWith("data:") || line.isEmpty()) {
                    out.flush();
                }
            }
            out.flush();
        } finally {
            if (!selfManaged) {
                replica.decrementActive();
            }
        }
    }

    /** Convenience overload — manages activeRequests internally. */
    public void streamForward(ReplicaState replica, InferenceRequest request, OutputStream out)
            throws Exception {
        streamForward(replica, request, out, false);
    }

    /** Remove the circuit breaker for a deregistered replica. */
    public void removeCircuitBreaker(String replicaId) {
        circuitBreakers.remove(replicaId);
        try { cbRegistry.remove(replicaId); } catch (Exception ignored) {}
    }

    private CompletableFuture<InferenceResponse> sendRequest(ReplicaState replica,
                                                              InferenceRequest request) {
        try {
            String body = objectMapper.writeValueAsString(request);
            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(replica.getBaseUrl() + "/generate"))
                    .header("Content-Type", "application/json")
                    .header("X-Request-Id", request.requestId())
                    .timeout(Duration.ofMillis(requestTimeoutMs))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            return httpClient.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString())
                    .thenApply(response -> {
                        if (response.statusCode() >= 500) {
                            throw new RuntimeException("Replica returned HTTP " + response.statusCode());
                        }
                        try {
                            return objectMapper.readValue(response.body(), InferenceResponse.class);
                        } catch (Exception e) {
                            throw new RuntimeException("Failed to parse replica response", e);
                        }
                    });
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
