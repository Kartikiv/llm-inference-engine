package com.example.replicasim.model;

public record InferenceResponse(
        String requestId,
        String generatedText,
        int outputTokens,
        String replicaId,
        String strategyUsed,
        double routingDecisionMs,
        double totalLatencyMs,
        boolean hedged,
        boolean cacheHit,
        double timeToFirstTokenMs,
        double queueWaitMs,
        int cachedTokens,
        boolean kvEvicted,
        double slotImportance
) {
    public InferenceResponse(String requestId, String generatedText, int outputTokens,
                             String replicaId, String strategyUsed,
                             double routingDecisionMs, double totalLatencyMs,
                             boolean hedged, boolean cacheHit) {
        this(requestId, generatedText, outputTokens, replicaId, strategyUsed,
                routingDecisionMs, totalLatencyMs, hedged, cacheHit,
                0.0, 0.0, 0, false, 0.0);
    }
}
