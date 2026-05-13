package com.example.router.controller;

import com.example.router.metrics.RouterMetrics;
import com.example.router.migration.KvMigrationCoordinator;
import com.example.router.proxy.AsyncProxyClient;
import com.example.router.replica.ReplicaRegistry;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.strategies.GreedyBinPackingStrategy;
import com.example.router.routing.strategies.MELLStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Dynamic replica management API.
 *
 * POST   /v1/admin/replicas              — register a new replica at runtime
 * DELETE /v1/admin/replicas/{id}         — remove a replica immediately
 * PUT    /v1/admin/replicas/{id}/drain   — stop new traffic, let in-flight finish
 * PUT    /v1/admin/replicas/{id}/enable  — re-enable a drained replica
 * GET    /v1/admin/replicas/{id}         — inspect a single replica
 *
 * No auth is wired here (add Spring Security for production).
 */
@RestController
@RequestMapping("/v1/admin/replicas")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private final ReplicaRegistry registry;
    private final RouterMetrics metrics;
    private final AsyncProxyClient proxyClient;
    private final MELLStrategy mellStrategy;
    private final GreedyBinPackingStrategy binPackingStrategy;
    private final KvMigrationCoordinator migrationCoordinator;

    public AdminController(ReplicaRegistry registry, RouterMetrics metrics,
                           AsyncProxyClient proxyClient, MELLStrategy mellStrategy,
                           GreedyBinPackingStrategy binPackingStrategy,
                           KvMigrationCoordinator migrationCoordinator) {
        this.registry = registry;
        this.metrics = metrics;
        this.proxyClient = proxyClient;
        this.mellStrategy = mellStrategy;
        this.binPackingStrategy = binPackingStrategy;
        this.migrationCoordinator = migrationCoordinator;
    }

    // ── Register a new replica ───────────────────────────────────────────────

    /**
     * Body: { "id": "replica-3", "url": "http://host:port", "slow": false }
     *
     * The replica starts as "not yet healthy". StatsPoller polls /stats every 100 ms
     * and marks it healthy once it responds successfully (3 consecutive failures
     * flip it unhealthy, so a single good response is enough to go live).
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> add(@RequestBody AddReplicaRequest req) {
        if (req.id() == null || req.id().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "id is required"));
        }
        if (req.url() == null || req.url().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "url is required"));
        }

        try {
            ReplicaState added = registry.addReplica(req.id(), req.url(),
                    req.slow() != null && req.slow());
            metrics.registerGaugesForReplica(added);  // wire into Prometheus immediately

            log.info("Admin: registered replica id={} url={}", req.id(), req.url());
            return ResponseEntity.status(HttpStatus.CREATED).body(replicaView(added,
                    "Replica registered. Will become healthy after first successful /stats poll (~100ms)."));

        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        }
    }

    // ── Drain — stop routing new requests, let in-flight finish ─────────────

    /**
     * Sets draining=true so RoutingEngine skips this replica for new traffic.
     * Existing in-flight requests complete normally.
     * Optionally auto-removes after a configurable grace period.
     *
     * Query param: ?gracePeriodSeconds=30 (default 0 = no auto-remove)
     */
    @PutMapping("/{id}/drain")
    public ResponseEntity<Map<String, Object>> drain(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") int gracePeriodSeconds) {

        try {
            registry.drainReplica(id);
            ReplicaState r = registry.findById(id).orElseThrow();

            if (gracePeriodSeconds > 0) {
                scheduleRemoval(id, gracePeriodSeconds);
                log.info("Admin: replica {} draining, will be removed in {}s", id, gracePeriodSeconds);
                return ResponseEntity.ok(replicaView(r,
                        "Draining. Will be auto-removed in " + gracePeriodSeconds + "s."));
            }

            log.info("Admin: replica {} set to draining", id);
            return ResponseEntity.ok(replicaView(r,
                    "Draining. Call DELETE /" + id + " when in-flight requests complete."));

        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    // ── Re-enable a drained replica ──────────────────────────────────────────

    @PutMapping("/{id}/enable")
    public ResponseEntity<Map<String, Object>> enable(@PathVariable String id) {
        return registry.findById(id)
                .map(r -> {
                    r.setDraining(false);
                    log.info("Admin: replica {} re-enabled", id);
                    return ResponseEntity.ok(replicaView(r, "Re-enabled. Traffic will resume."));
                })
                .orElse(ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("error", "Replica not found: " + id)));
    }

    // ── Remove a replica immediately ─────────────────────────────────────────

    /**
     * Removes the replica from the routing pool and cleans up its circuit breaker
     * and Prometheus gauges. Any in-flight requests to it may still complete.
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> remove(@PathVariable String id) {
        try {
            ReplicaState removed = registry.removeReplica(id);
            metrics.removeGaugesForReplica(id);   // clean up Prometheus meters
            proxyClient.removeCircuitBreaker(id); // clean up circuit breaker

            log.info("Admin: removed replica id={}", id);
            return ResponseEntity.ok(Map.of(
                    "id", id,
                    "status", "removed",
                    "activeRequestsAtRemoval", removed.getActiveRequests().get(),
                    "totalForwarded", removed.getTotalForwarded()
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    // ── Inspect a single replica ─────────────────────────────────────────────

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id) {
        return registry.findById(id)
                .map(r -> ResponseEntity.ok(replicaView(r, null)))
                .orElse(ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("error", "Replica not found: " + id)));
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private void scheduleRemoval(String id, int delaySecs) {
        Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())
                .schedule(() -> {
                    try {
                        registry.removeReplica(id);
                        metrics.removeGaugesForReplica(id);
                        proxyClient.removeCircuitBreaker(id);
                        log.info("Auto-removed drained replica {}", id);
                    } catch (Exception e) {
                        log.warn("Auto-remove of {} failed: {}", id, e.getMessage());
                    }
                }, delaySecs, TimeUnit.SECONDS);
    }

    // ── Clear KV cache on all replicas ───────────────────────────────────────

    /**
     * POST /v1/admin/replicas/cache/clear
     *
     * Fans out a POST /reset/cache to every registered replica in parallel.
     * Useful before a load test to ensure a cold-cache baseline.
     */
    @PostMapping("/cache/clear")
    public ResponseEntity<Map<String, Object>> clearCache(
            @RequestParam(required = false) String policy) {
        var replicas = registry.getAllReplicas();
        var client = java.net.http.HttpClient.newHttpClient();
        int cleared = 0;
        for (ReplicaState r : replicas) {
            try {
                String suffix = policy != null && !policy.isBlank()
                        ? "?policy=" + java.net.URLEncoder.encode(policy, java.nio.charset.StandardCharsets.UTF_8)
                        : "";
                var req = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(r.getBaseUrl() + "/reset/cache" + suffix))
                        .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                        .timeout(java.time.Duration.ofSeconds(5))
                        .build();
                var resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
                if (resp.statusCode() == 200) { cleared++; }
                log.info("Cache clear {} → HTTP {}", r.getId(), resp.statusCode());
            } catch (Exception e) {
                log.warn("Cache clear failed for {}: {}", r.getId(), e.getMessage());
            }
        }
        return ResponseEntity.ok(Map.of(
                "cleared", cleared,
                "total", replicas.size(),
                "policy", policy != null && !policy.isBlank() ? policy : "unchanged"
        ));
    }

    // ── MELL migration stats ─────────────────────────────────────────────────

    /**
     * GET /v1/admin/mell/stats
     *
     * Returns counters from the MELLStrategy:
     *   migrationsEvaluated — requests where KV pressure triggered cost-benefit check
     *   migrationsExecuted  — requests actually re-routed to a less-loaded replica
     *   estimatedSavedMs    — cumulative estimated latency saved by migrations
     *   migrationRate       — fraction of evaluations that resulted in a migration
     */
    @GetMapping("/mell/stats")
    public ResponseEntity<Map<String, Object>> mellStats() {
        long evaluated = mellStrategy.getMigrationsEvaluated();
        long executed  = mellStrategy.getMigrationsExecuted();
        double savedMs = mellStrategy.getEstimatedSavedMs();
        double rate    = evaluated > 0 ? (double) executed / evaluated : 0.0;

        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("migrationsEvaluated", evaluated);
        body.put("migrationsExecuted", executed);
        body.put("estimatedSavedMs", Math.round(savedMs));
        body.put("migrationRate", String.format("%.1f%%", rate * 100));
        body.put("binPackDecisions", binPackingStrategy.getDecisions());
        body.put("binPackPacked", binPackingStrategy.getPacked());
        body.put("avgPackingEfficiency", String.format("%.1f%%",
                binPackingStrategy.getAveragePackingEfficiency() * 100));
        body.put("kvMigrationAttempted", migrationCoordinator.getAttempted());
        body.put("kvMigrationSucceeded", migrationCoordinator.getSucceeded());
        body.put("kvMigrationFailed", migrationCoordinator.getFailed());
        body.put("kvMigrationSkipped", migrationCoordinator.getSkipped());
        body.put("kvMigrationTotalCostMs", Math.round(migrationCoordinator.getTotalCostMs()));
        return ResponseEntity.ok(body);
    }

    /**
     * GET /v1/admin/mell/max-flow
     *
     * Lightweight offline-style topology check exposed through the service UI.
     * The source->router edge defaults to 10 Gbps. Each healthy replica gets a
     * router->replica edge based on current memory pressure, and a
     * replica->sink edge based on observed decode throughput. The min of those
     * edges is the practical max flow estimate for request-serving capacity.
     *
     * NOTE: This is a synthetic topology visualization, not real network monitoring.
     * Ingress, NIC, and service capacities are heuristic estimates derived from
     * compute memory pressure and decode latency, not measured network throughput.
     */
    @GetMapping("/mell/max-flow")
    public ResponseEntity<Map<String, Object>> maxFlow() {
        var healthy = registry.getHealthyReplicas();
        // Synthetic ingress capacity (not measured). Override via configuration if needed.
        double ingressGbps = 10.0;
        double routerToReplicas = 0.0;
        double replicaToSink = 0.0;
        var edges = new java.util.ArrayList<Map<String, Object>>();

        for (ReplicaState r : healthy) {
            // Synthetic: derived from compute memory pressure proxy, not real NIC bandwidth.
            double nicGbps = Math.max(0.1, 2.5 * (1.0 - Math.min(0.95, r.getComputeMemUsedPercent())));
            double serviceGbps = Math.max(0.1, 2.5 / Math.max(1.0, r.getEwmDecodeMs()));
            routerToReplicas += nicGbps;
            replicaToSink += serviceGbps;
            edges.add(Map.of(
                    "replica", r.getId(),
                    "routerToReplicaGbps", round2(nicGbps),
                    "replicaServiceGbps", round2(serviceGbps),
                    "queueDepth", r.getQueueDepth(),
                    "slotUtilization", r.getSlotUtilization()
            ));
        }

        double maxFlow = Math.min(ingressGbps, Math.min(routerToReplicas, replicaToSink));
        String bottleneck = maxFlow == ingressGbps ? "ingress"
                : maxFlow == routerToReplicas ? "router_to_replica" : "replica_service";
        return ResponseEntity.ok(Map.of(
                "ingressGbps", ingressGbps,
                "routerToReplicasGbps", round2(routerToReplicas),
                "replicaServiceGbps", round2(replicaToSink),
                "estimatedMaxFlowGbps", round2(maxFlow),
                "bottleneck", bottleneck,
                "edges", edges
        ));
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private Map<String, Object> replicaView(ReplicaState r, String message) {
        var map = new java.util.LinkedHashMap<String, Object>();
        map.put("id", r.getId());
        map.put("url", r.getBaseUrl());
        map.put("healthy", r.isHealthy());
        map.put("draining", r.isDraining());
        map.put("slow", r.isSlow());
        map.put("queueDepth", r.getQueueDepth());
        map.put("runningRequests", r.getRunningRequests());
        map.put("activeRequests", r.getActiveRequests().get());
        map.put("ewmPrefillMs", r.getEwmPrefillMs());
        map.put("ewmTimeToFirstTokenMs", r.getEwmTimeToFirstTokenMs());
        map.put("kvEvictions", r.getKvEvictions());
        map.put("avgSlotImportance", r.getAvgSlotImportance());
        map.put("kvEvictionPolicy", r.getKvEvictionPolicy());
        map.put("backend", r.getBackend());
        map.put("kvTransferEnabled", r.isKvTransferEnabled());
        map.put("kvTransferBackend", r.getKvTransferBackend());
        map.put("kvTransferRole", r.getKvTransferRole());
        map.put("prefixCacheHitRate", r.getPrefixCacheHitRate());
        map.put("cpuUsagePercent", r.getCpuUsagePercent());
        map.put("totalForwarded", r.getTotalForwarded());
        map.put("consecutiveFailures", r.getConsecutiveFailures());
        if (message != null) map.put("message", message);
        return map;
    }

    public record AddReplicaRequest(String id, String url, Boolean slow) {}
}
