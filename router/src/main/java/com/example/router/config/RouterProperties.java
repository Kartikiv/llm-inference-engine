package com.example.router.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

@ConfigurationProperties(prefix = "router")
public record RouterProperties(
        @DefaultValue("cache-affinity") String defaultStrategy,
        HedgingProperties hedging,
        AdmissionProperties admission,
        long requestTimeoutMs,
        @DefaultValue List<ReplicaConfig> replicas,  // empty list when not configured (k8s: replicas self-register)
        CircuitBreakerProperties circuitBreaker,
        MigrationProperties migration,
        BinPackProperties binPack
) {

    public record HedgingProperties(boolean enabled, double multiplier) {}

    public record AdmissionProperties(int maxQueueDepth, int rateLimitPerSecond) {}

    public record ReplicaConfig(String id, String url, boolean slow) {}

    public record CircuitBreakerProperties(
            int failureRateThreshold,
            int waitDurationInOpenStateSeconds,
            int slidingWindowSize
    ) {}

    public record MigrationProperties(
            @DefaultValue("100") int defaultOutputTokens,
            @DefaultValue("200") int baselinePromptTokens
    ) {}

    public record BinPackProperties(
            @DefaultValue("8192") double vramTokenBudget,
            @DefaultValue("4096") double flopTokenBudget
    ) {}
}
