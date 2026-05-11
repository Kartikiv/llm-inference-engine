package com.example.replicasim.model;

public record InferenceRequest(
        String requestId,
        String prompt,
        int promptTokens,
        int maxOutputTokens,
        String strategy
) {}
