package com.example.replicasim.kafka;

import com.example.replicasim.model.InferenceRequest;
import com.example.replicasim.model.InferenceResponse;
import com.example.replicasim.service.ReplicaSimService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Kafka consumer for the async inference path.
 * Active only when replica.kafka.enabled=true.
 *
 * Each replica instance is assigned one Kafka partition of "llm-requests"
 * (configured via replica.kafka-partition, defaulting to 0).
 * Using explicit partition assignment (not consumer-group rebalancing) ensures that
 * a given replica always processes the same partition, preserving KV-cache locality.
 *
 * Consumer config (in application.yml):
 *   - auto-offset-reset: earliest     (process all queued requests after restart)
 *   - value-deserializer: JsonDeserializer targeting InferenceRequest
 *   - spring.json.use.type.headers=false to ignore router's cross-module type headers
 *
 * Responses are published to "llm-responses" keyed by requestId so the router's
 * response consumer group can distribute the load across partitions.
 */
@Component
@ConditionalOnProperty(name = "replica.kafka.enabled", havingValue = "true")
public class KafkaInferenceConsumer {

    private static final Logger log = LoggerFactory.getLogger(KafkaInferenceConsumer.class);

    private static final String RESPONSES_TOPIC = "llm-responses";

    private final ReplicaSimService service;
    private final KafkaTemplate<String, InferenceResponse> kafkaTemplate;

    @Value("${replica.id:replica-0}")
    private String replicaId;

    public KafkaInferenceConsumer(ReplicaSimService service,
                                   KafkaTemplate<String, InferenceResponse> kafkaTemplate) {
        this.service = service;
        this.kafkaTemplate = kafkaTemplate;
    }

    /**
     * Consume from the replica's dedicated partition of "llm-requests".
     * Partition is configured via replica.kafka-partition (default 0).
     *
     * Explicit topicPartitions assignment (not consumer group) ensures stable
     * replica ↔ partition affinity: replica-0 always owns partition 0, etc.
     * groupId is still set for offset commit tracking.
     */
    @KafkaListener(
            topicPartitions = @org.springframework.kafka.annotation.TopicPartition(
                    topic = "llm-requests",
                    partitions = "${replica.kafka-partition:0}"
            ),
            groupId = "replica-consumer-#{T(java.lang.System).getenv('REPLICA_ID') ?: 'replica-0'}"
    )
    public void onRequest(InferenceRequest request) {
        log.debug("Kafka request received: requestId={} replica={}", request.requestId(), replicaId);
        try {
            InferenceResponse response = service.process(request);
            kafkaTemplate.send(RESPONSES_TOPIC, request.requestId(), response)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            log.error("Failed to publish response for requestId={}: {}",
                                    request.requestId(), ex.getMessage());
                        }
                    });
        } catch (Exception e) {
            log.error("Processing failed for requestId={}: {}", request.requestId(), e.getMessage(), e);
            // Publish an error response so the router's future completes rather than timing out
            InferenceResponse errorResp = new InferenceResponse(
                    request.requestId(), "error: " + e.getMessage(),
                    0, replicaId, request.strategy(), 0.0, 0.0, false, false);
            kafkaTemplate.send(RESPONSES_TOPIC, request.requestId(), errorResp);
        }
    }
}
