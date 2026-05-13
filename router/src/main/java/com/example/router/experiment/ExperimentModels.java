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
            double ttftSloMs,
            double tpotSloMs,
            double e2eSloMs,
            int expectedReplicas,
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
            double tpotMs,
            boolean sloMet,
            double kvUtilization,
            double kvImbalance,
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
            double p95TpotMs,
            double sloAttainmentRate,
            double sloGoodputRps,
            double cacheHitRate,
            double avgCachedTokens,
            double usefulCacheReuseRatio,
            double evictionRate,
            double throughputRps,
            double avgKvUtilization,
            double p95KvUtilization,
            double kvImbalance,
            double tailAmplification,
            double replicaEntropy,
            double fairnessScore,
            int observedReplicas,
            int minPodsForSlo,
            long migrationAttempted,
            long migrationSucceeded,
            double migrationTotalCostMs,
            double migrationEstimatedSavedMs,
            double migrationNetBenefitMs,
            double p95ImprovementVsBaselinePct,
            double ttftP95ImprovementVsBaselinePct,
            double p95CiLowMs,
            double p95CiHighMs,
            Map<String, Integer> replicaCounts,
            String interpretation
    ) {}
}
