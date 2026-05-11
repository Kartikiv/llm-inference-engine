package com.example.router.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record InferenceRequest(
        String requestId,
        String prompt,
        int promptTokens,
        int maxOutputTokens,
        String strategy   // round-robin | least-queue | intelligent | cache-affinity | mell | mell-bin-pack
) {
    public InferenceRequest {
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        if (promptTokens <= 0) {
            // Estimate: ~4 chars per token
            promptTokens = Math.max(1, (prompt == null ? 0 : prompt.length()) / 4);
        }
        if (maxOutputTokens <= 0) {
            maxOutputTokens = 256;
        }
    }
}
