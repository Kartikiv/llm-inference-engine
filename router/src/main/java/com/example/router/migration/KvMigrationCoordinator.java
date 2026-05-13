package com.example.router.migration;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;

@Component
public class KvMigrationCoordinator {

    private static final Logger log = LoggerFactory.getLogger(KvMigrationCoordinator.class);
    private static final int MIN_EXPORTABLE_TOKENS = 5;

    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();

    private final AtomicLong attempted = new AtomicLong();
    private final AtomicLong succeeded = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();
    private final DoubleAdder totalCostMs = new DoubleAdder();

    public KvMigrationCoordinator(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public boolean migrate(ReplicaState source, ReplicaState target,
                           InferenceRequest request, String reason) {
        if (source == null || target == null || source.getId().equals(target.getId())) {
            skipped.incrementAndGet();
            return false;
        }
        if (!source.isKvTransferEnabled() || !target.isKvTransferEnabled()) {
            skipped.incrementAndGet();
            return false;
        }

        long startNs = System.nanoTime();
        String migrationId = request.requestId() + "-" + reason + "-" + UUID.randomUUID();
        try {
            JsonNode exported = post(source.getBaseUrl() + "/kv/export", Map.of(
                    "migrationId", migrationId,
                    "prompt", request.prompt() != null ? request.prompt() : ""));
            String filename = exported.path("filename").asText("");
            int cachedTokens = exported.path("estimatedCachedTokens").asInt(0);
            if (filename.isBlank() || cachedTokens < MIN_EXPORTABLE_TOKENS) {
                skipped.incrementAndGet();
                return false;
            }
            attempted.incrementAndGet();
            copyMigrationFile(source, target, filename);

            JsonNode imported = post(target.getBaseUrl() + "/kv/import", Map.of(
                    "migrationId", migrationId,
                    "filename", filename,
                    "prompt", request.prompt() != null ? request.prompt() : ""));
            int restored = imported.path("nRestored").asInt(0);
            double costMs = (System.nanoTime() - startNs) / 1_000_000.0;
            totalCostMs.add(costMs);
            if (restored > 0) {
                succeeded.incrementAndGet();
                log.info("KV migration {} {} -> {} restored={} costMs={:.1f}",
                        reason, source.getId(), target.getId(), restored, costMs);
                return true;
            }
            failed.incrementAndGet();
            return false;
        } catch (Exception e) {
            if (isNoExportableSlot(e)) {
                skipped.incrementAndGet();
            } else {
                failed.incrementAndGet();
            }
            log.warn("KV migration {} {} -> {} failed: {}",
                    reason, source.getId(), target.getId(), e.getMessage());
            return false;
        }
    }

    public boolean migrateBestSource(List<ReplicaState> replicas, ReplicaState target,
                                     InferenceRequest request, String reason) {
        return replicas.stream()
                .filter(r -> !r.getId().equals(target.getId()))
                .filter(ReplicaState::isHealthy)
                .filter(ReplicaState::isKvTransferEnabled)
                .sorted(Comparator.comparingDouble(ReplicaState::getAvgCachedTokens).reversed())
                .anyMatch(source -> migrate(source, target, request, reason));
    }

    private JsonNode post(String url, Map<String, Object> body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(35))
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new RuntimeException("HTTP " + response.statusCode() + " from " + url + ": " + response.body());
        }
        return mapper.readTree(response.body());
    }

    private static boolean isNoExportableSlot(Exception e) {
        String message = e.getMessage();
        return message != null
                && message.contains("/kv/export")
                && message.contains("HTTP 409");
    }

    private void copyMigrationFile(ReplicaState source, ReplicaState target, String filename) throws Exception {
        HttpRequest download = HttpRequest.newBuilder()
                .uri(URI.create(source.getBaseUrl() + "/kv/files/" + filename))
                .timeout(Duration.ofSeconds(35))
                .GET()
                .build();
        HttpResponse<byte[]> file = httpClient.send(download, HttpResponse.BodyHandlers.ofByteArray());
        if (file.statusCode() >= 300) {
            throw new RuntimeException("Could not download migration file " + filename
                    + " from " + source.getId() + ": HTTP " + file.statusCode());
        }
        HttpRequest upload = HttpRequest.newBuilder()
                .uri(URI.create(target.getBaseUrl() + "/kv/files/" + filename))
                .header("Content-Type", "application/octet-stream")
                .timeout(Duration.ofSeconds(35))
                .POST(HttpRequest.BodyPublishers.ofByteArray(file.body()))
                .build();
        HttpResponse<String> uploaded = httpClient.send(upload, HttpResponse.BodyHandlers.ofString());
        if (uploaded.statusCode() >= 300) {
            throw new RuntimeException("Could not upload migration file " + filename
                    + " to " + target.getId() + ": HTTP " + uploaded.statusCode());
        }
    }

    public long getAttempted() { return attempted.get(); }
    public long getSucceeded() { return succeeded.get(); }
    public long getFailed() { return failed.get(); }
    public long getSkipped() { return skipped.get(); }
    public double getTotalCostMs() { return totalCostMs.sum(); }
}
