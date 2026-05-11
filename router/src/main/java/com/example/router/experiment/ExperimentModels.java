package com.example.router.experiment;

import java.util.List;
import java.util.Map;

public final class ExperimentModels {
    private ExperimentModels() {}

    public record ExperimentRequest(
            String experiment,
            List<String> strategies,
            List<String> evictionPolicies,
            int runsPerConfig,
            int requestsPerRun,
            int concurrency,
            int maxOutputTokens,
            boolean clearCacheBetweenRuns,
            long seed
    ) {}

    public record ExperimentJob(
            String id,
            String status,
            String experiment,
            long startedAtMs,
            long completedAtMs,
            int completedRequests,
            int totalRequests,
            Map<String, Object> metadata,
            List<RequestRow> rows,
            List<StrategySummary> summaries
    ) {}

    public record RequestRow(
            String experimentId,
            String experiment,
            String strategy,
            String evictionPolicy,
            int run,
            int sequence,
            String promptClass,
            int promptTokens,
            int maxOutputTokens,
            String replicaId,
            int status,
            String error,
            double latencyMs,
            double timeToFirstTokenMs,
            double queueWaitMs,
            int outputTokens,
            int cachedTokens,
            boolean cacheHit,
            boolean kvEvicted,
            boolean hedged,
            double slotImportance,
            long timestampMs
    ) {}

    public record StrategySummary(
            String strategy,
            String evictionPolicy,
            int runs,
            int requests,
            int successes,
            int errors,
            double avgLatencyMs,
            double p50LatencyMs,
            double p90LatencyMs,
            double p95LatencyMs,
            double p99LatencyMs,
            double avgTtftMs,
            double p90TtftMs,
            double p95TtftMs,
            double cacheHitRate,
            double avgCachedTokens,
            double evictionRate,
            double throughputRps,
            double tailAmplification,
            double replicaEntropy,
            double fairnessScore,
            double p95ImprovementVsBaselinePct,
            double ttftP95ImprovementVsBaselinePct,
            double p95CiLowMs,
            double p95CiHighMs,
            Map<String, Integer> replicaCounts,
            String interpretation
    ) {}
}
