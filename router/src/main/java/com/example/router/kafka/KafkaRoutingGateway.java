package com.example.router.kafka;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaRegistry;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.RoutingEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/**
 * Publishes an inference request to the Kafka "llm-requests" topic and returns
 * immediately — fire and forget.
 *
 * This is intentionally decoupled from the response lifecycle.  The caller
 * (RouterController) must first register the job in {@link JobStore} to obtain
 * a CompletableFuture, THEN call {@link #publish}.  That ordering ensures the
 * future exists before the response could possibly arrive on "llm-responses".
 *
 * Partition ↔ replica mapping:
 *   Sort all replica IDs lexicographically; the index is the partition number.
 *   replica-0 → partition 0, replica-1 → partition 1, etc.
 *   Deterministic across router restarts — preserves KV-cache slot affinity
 *   because each replica always consumes the same partition.
 */
@Component
@ConditionalOnProperty(name = "router.kafka.enabled", havingValue = "true")
public class KafkaRoutingGateway {

    private static final Logger log = LoggerFactory.getLogger(KafkaRoutingGateway.class);

    public static final String REQUESTS_TOPIC  = "llm-requests";
    public static final String RESPONSES_TOPIC = "llm-responses";

    private final KafkaTemplate<String, InferenceRequest> kafkaTemplate;
    private final RoutingEngine routingEngine;
    private final ReplicaRegistry replicaRegistry;

    public KafkaRoutingGateway(KafkaTemplate<String, InferenceRequest> kafkaTemplate,
                                RoutingEngine routingEngine,
                                ReplicaRegistry replicaRegistry) {
        this.kafkaTemplate   = kafkaTemplate;
        this.routingEngine   = routingEngine;
        this.replicaRegistry = replicaRegistry;
    }

    /**
     * Route the request to the best replica and publish to its Kafka partition.
     * Returns immediately — the caller must poll JobStore for the result.
     *
     * @throws RuntimeException if Kafka publish fails synchronously (rare)
     */
    public void publish(InferenceRequest request) {
        ReplicaState chosen    = routingEngine.selectReplica(request);
        int          partition = partitionForReplica(chosen.getId());

        log.debug("Kafka publish requestId={} → replica={} partition={}",
                request.requestId(), chosen.getId(), partition);

        kafkaTemplate.send(REQUESTS_TOPIC, partition, request.requestId(), request)
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("Kafka publish failed requestId={}: {}",
                                request.requestId(), ex.getMessage());
                    } else {
                        log.debug("Published requestId={} offset={}",
                                request.requestId(),
                                result.getRecordMetadata().offset());
                    }
                });
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private int partitionForReplica(String replicaId) {
        List<String> sorted = replicaRegistry.getAllReplicas().stream()
                .map(ReplicaState::getId)
                .sorted(Comparator.naturalOrder())
                .toList();
        int idx = sorted.indexOf(replicaId);
        if (idx < 0) {
            log.warn("Replica {} not in registry; defaulting to partition 0", replicaId);
            return 0;
        }
        return idx;
    }
}
