package com.example.router.replica;

import com.example.router.metrics.RouterMetrics;
import com.example.router.proxy.AsyncProxyClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Polls every replica's /stats endpoint every 100 ms concurrently.
 * Updates ReplicaState atomically via volatile writes.
 *
 * Auto-eviction: dynamically registered replicas (registered via AdminController
 * or self-registration) are automatically removed after 30 consecutive poll failures
 * (~3 seconds of downtime). Statically configured replicas are only marked unhealthy
 * — they stay in the registry so they can recover when the process comes back.
 */
@Component
public class StatsPoller {

    private static final Logger log = LoggerFactory.getLogger(StatsPoller.class);

    /** Dynamic replicas are evicted after this many consecutive failures (~3 s at 100 ms interval). */
    private static final int AUTO_EVICT_THRESHOLD = 30;

    private final ReplicaRegistry registry;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final RouterMetrics metrics;
    private final AsyncProxyClient proxyClient;

    public StatsPoller(ReplicaRegistry registry, HttpClient httpClient,
                       RouterMetrics metrics, AsyncProxyClient proxyClient) {
        this.registry = registry;
        this.httpClient = httpClient;
        this.objectMapper = new ObjectMapper();
        this.metrics = metrics;
        this.proxyClient = proxyClient;
    }

    @Scheduled(fixedDelay = 100)
    public void pollAll() {
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (ReplicaState replica : registry.getAllReplicas()) {
            futures.add(pollReplica(replica));
        }
        // Fire-and-forget: don't block the scheduler thread
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .exceptionally(ex -> {
                    log.debug("Stats poll batch error: {}", ex.getMessage());
                    return null;
                });
    }

    private CompletableFuture<Void> pollReplica(ReplicaState replica) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(replica.getBaseUrl() + "/stats"))
                .timeout(Duration.ofMillis(500))
                .GET()
                .build();

        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenAccept(response -> {
                    if (response.statusCode() == 200) {
                        parseAndUpdate(replica, response.body());
                    } else {
                        replica.recordPollFailure();
                        log.warn("Replica {} returned HTTP {} on /stats", replica.getId(), response.statusCode());
                        maybeEvict(replica);
                    }
                })
                .exceptionally(ex -> {
                    replica.recordPollFailure();
                    log.debug("Replica {} /stats unreachable: {}", replica.getId(), ex.getMessage());
                    maybeEvict(replica);
                    return null;
                });
    }

    /**
     * Remove a dynamic replica that has been unreachable for AUTO_EVICT_THRESHOLD polls.
     * Static replicas are left in the registry (marked unhealthy) so they can recover.
     */
    private void maybeEvict(ReplicaState replica) {
        if (!replica.isDynamic()) return;
        if (replica.getConsecutiveFailures() < AUTO_EVICT_THRESHOLD) return;
        // Grace period: never evict within 2 minutes of registration.
        // New HPA-scaled pods can take 30-60 s for llama.cpp to load the model;
        // without this guard they would be evicted after only ~3 s of poll failures.
        if (System.currentTimeMillis() - replica.getRegisteredAtMs() < 120_000) return;
        // Guard: try removing (registry.removeReplica is idempotent on missing id)
        try {
            registry.removeReplica(replica.getId());
            metrics.removeGaugesForReplica(replica.getId());
            proxyClient.removeCircuitBreaker(replica.getId());
            log.warn("Auto-evicted unreachable dynamic replica id={} after {} consecutive failures",
                    replica.getId(), AUTO_EVICT_THRESHOLD);
        } catch (IllegalArgumentException ignored) {
            // Already removed by a concurrent call — safe to ignore
        }
    }

    private void parseAndUpdate(ReplicaState replica, String json) {
        try {
            JsonNode node = objectMapper.readTree(json);
            replica.updateFromStats(
                    node.path("queueDepth").asInt(0),
                    node.path("runningRequests").asInt(0),
                    node.path("kvCacheUsedPercent").asDouble(0.0),
                    node.path("ewmPrefillMs").asDouble(50.0),
                    node.path("ewmDecodeMs").asDouble(3.0),
                    node.path("computeMemUsedPercent").asDouble(0.5),
                    node.path("cacheHits").asLong(0),
                    node.path("cacheMisses").asLong(0),
                    node.path("totalProcessed").asLong(0),
                    node.path("avgCachedTokens").asDouble(0.0),
                    node.path("slotUtilization").asDouble(0.0),
                    node.path("kvEvictions").asLong(0),
                    node.path("avgSlotImportance").asDouble(0.0),
                    node.path("ewmTimeToFirstTokenMs").asDouble(0.0),
                    node.path("kvEvictionPolicy").asText("weighted"),
                    node.path("backend").asText("llama-cpp"),
                    node.path("kvTransferEnabled").asBoolean(false),
                    node.path("kvTransferBackend").asText("none"),
                    node.path("kvTransferRole").asText("none"),
                    node.path("prefixCacheHitRate").asDouble(0.0),
                    node.path("cpuUsagePercent").asDouble(0.0)
            );
        } catch (Exception e) {
            replica.recordPollFailure();
            log.warn("Failed to parse stats from {}: {}", replica.getId(), e.getMessage());
        }
    }
}
