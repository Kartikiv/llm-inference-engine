package com.example.router.kafka;

import com.example.router.model.InferenceResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes InferenceResponse messages from "llm-responses" and resolves the
 * matching CompletableFuture in {@link JobStore}.
 *
 * The router's GET /v1/jobs/{jobId} endpoint blocks a virtual thread on that
 * future — this listener is what unblocks it.
 */
@Component
@ConditionalOnProperty(name = "router.kafka.enabled", havingValue = "true")
public class KafkaResponseListener {

    private static final Logger log = LoggerFactory.getLogger(KafkaResponseListener.class);

    private final JobStore jobStore;

    public KafkaResponseListener(JobStore jobStore) {
        this.jobStore = jobStore;
    }

    @KafkaListener(topics = KafkaRoutingGateway.RESPONSES_TOPIC,
                   groupId = "router-response-group")
    public void onResponse(InferenceResponse response) {
        log.debug("Response arrived: requestId={} replicaId={} latencyMs={}",
                response.requestId(), response.replicaId(), response.totalLatencyMs());
        jobStore.complete(response.requestId(), response);
    }
}
