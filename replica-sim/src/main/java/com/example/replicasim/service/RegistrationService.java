package com.example.replicasim.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Handles self-registration and graceful deregistration with the router.
 *
 * On startup:  POST /v1/admin/replicas  →  register this instance
 * On shutdown: DELETE /v1/admin/replicas/{id}  →  remove from pool
 * Heartbeat:   PUT /v1/admin/replicas/{id}/enable  every 30 s  →  proves liveness
 *              (router's StatsPoller is the primary health check, but this adds
 *               an explicit keepalive when replica is healthy)
 *
 * Multi-machine setup: set ROUTER_URL to the router's host:port.
 * The replica's own URL (REPLICA_SELF_URL) must be reachable from the router.
 *
 * Example (machine B registering with router on machine A):
 *   ROUTER_URL=http://192.168.1.10:8080
 *   REPLICA_SELF_URL=http://192.168.1.20:8081
 */
@Service
public class RegistrationService {

    private static final Logger log = LoggerFactory.getLogger(RegistrationService.class);

    @Value("${replica.id:replica-0}")
    private String replicaId;

    @Value("${replica.self-url:}")
    private String selfUrl;                // e.g. http://192.168.1.20:8081

    @Value("${replica.router-url:}")
    private String routerUrl;             // e.g. http://192.168.1.10:8080

    @Value("${server.port:8081}")
    private int port;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private ScheduledExecutorService heartbeatScheduler;
    private volatile boolean registered = false;

    @PostConstruct
    public void register() {
        if (routerUrl == null || routerUrl.isBlank()) {
            log.info("replica.router-url not set — skipping self-registration (static config mode)");
            return;
        }

        // Derive self-url from port if not explicitly set
        String url = selfUrl != null && !selfUrl.isBlank()
                ? selfUrl
                : "http://localhost:" + port;

        // Retry registration up to 10 times (router may still be starting)
        for (int attempt = 1; attempt <= 10; attempt++) {
            try {
                String body = objectMapper.writeValueAsString(
                        Map.of("id", replicaId, "url", url, "slow", false));

                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(routerUrl + "/v1/admin/replicas"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .timeout(Duration.ofSeconds(5))
                        .build();

                HttpResponse<String> resp = httpClient.send(req,
                        HttpResponse.BodyHandlers.ofString());

                if (resp.statusCode() == 201 || resp.statusCode() == 409) {
                    // 201 = registered, 409 = already registered (idempotent)
                    registered = true;
                    log.info("Registered with router at {} as id={} url={}",
                            routerUrl, replicaId, url);
                    startHeartbeat();
                    return;
                }
                log.warn("Registration attempt {}/10 failed: HTTP {}", attempt, resp.statusCode());
            } catch (Exception e) {
                log.warn("Registration attempt {}/10 failed: {}", attempt, e.getMessage());
            }
            try { Thread.sleep(3000); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.error("Could not register with router after 10 attempts — operating in degraded mode");
    }

    /**
     * Sends a periodic keepalive so the router knows this replica is still alive
     * even if no requests are in-flight. Complements the StatsPoller health check.
     */
    private void startHeartbeat() {
        heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("replica-heartbeat").factory());
        heartbeatScheduler.scheduleAtFixedRate(this::sendHeartbeat, 30, 30, TimeUnit.SECONDS);
    }

    private void sendHeartbeat() {
        if (!registered || routerUrl == null || routerUrl.isBlank()) return;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(routerUrl + "/v1/admin/replicas/" + replicaId + "/enable"))
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(3))
                    .build();
            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() == 404) {
                // Replica was evicted (e.g. router restarted, or grace period expired).
                // Re-register so the router picks us up again.
                log.info("Router doesn't know us (404 on heartbeat) — re-registering id={}", replicaId);
                registered = false;
                register();
            }
        } catch (Exception e) {
            log.debug("Heartbeat failed (router may be temporarily unreachable): {}", e.getMessage());
        }
    }

    @PreDestroy
    public void deregister() {
        if (!registered || routerUrl == null || routerUrl.isBlank()) return;
        if (heartbeatScheduler != null) heartbeatScheduler.shutdownNow();
        try {
            // Drain first — stop new traffic before removing
            HttpRequest drain = HttpRequest.newBuilder()
                    .uri(URI.create(routerUrl + "/v1/admin/replicas/" + replicaId + "/drain"))
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(3))
                    .build();
            httpClient.send(drain, HttpResponse.BodyHandlers.discarding());

            // Give in-flight requests 3 s to complete, then remove
            Thread.sleep(3000);

            HttpRequest delete = HttpRequest.newBuilder()
                    .uri(URI.create(routerUrl + "/v1/admin/replicas/" + replicaId))
                    .DELETE()
                    .timeout(Duration.ofSeconds(3))
                    .build();
            httpClient.send(delete, HttpResponse.BodyHandlers.discarding());

            log.info("Deregistered from router id={}", replicaId);
        } catch (Exception e) {
            log.warn("Deregistration failed (router may be down): {}", e.getMessage());
        }
    }
}
