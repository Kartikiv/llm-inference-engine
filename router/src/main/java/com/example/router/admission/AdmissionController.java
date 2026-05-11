package com.example.router.admission;

import com.example.router.exception.RouterException;
import com.example.router.replica.ReplicaRegistry;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Two-layer admission gate:
 * 1. Global queue-depth check: reject with 503 if total queue > maxQueueDepth.
 * 2. Per-client token-bucket rate limit: reject with 429 if over rateLimitPerSecond.
 *
 * Both checks run before any proxy work — fails fast without building queue.
 */
@Component
public class AdmissionController {

    private final ReplicaRegistry registry;
    private final int maxQueueDepth;
    private final int rateLimitPerSecond;

    private final ConcurrentHashMap<String, RateLimiter> rateLimiters = new ConcurrentHashMap<>();
    private final RateLimiterRegistry rlRegistry;

    public AdmissionController(
            ReplicaRegistry registry,
            @Value("${router.admission.max-queue-depth:1000}") int maxQueueDepth,
            @Value("${router.admission.rate-limit-per-second:200}") int rateLimitPerSecond
    ) {
        this.registry = registry;
        this.maxQueueDepth = maxQueueDepth;
        this.rateLimitPerSecond = rateLimitPerSecond;

        RateLimiterConfig config = RateLimiterConfig.custom()
                .limitForPeriod(rateLimitPerSecond)
                .limitRefreshPeriod(Duration.ofSeconds(1))
                .timeoutDuration(Duration.ZERO)  // fail immediately if no token
                .build();
        this.rlRegistry = RateLimiterRegistry.of(config);
    }

    /**
     * Check both admission gates. Throws RouterException on rejection.
     * @param clientIp  source IP for per-client rate limiting
     */
    public void check(String clientIp) {
        int totalQueue = registry.totalQueueDepth();
        if (totalQueue > maxQueueDepth) {
            throw new RouterException.SystemOverloadedException(totalQueue, maxQueueDepth);
        }

        String key = clientIp != null ? clientIp : "unknown";
        RateLimiter rl = rateLimiters.computeIfAbsent(key,
                id -> rlRegistry.rateLimiter(id));
        if (!rl.acquirePermission(1)) {
            throw new RouterException.RateLimitExceededException(key);
        }
    }
}
