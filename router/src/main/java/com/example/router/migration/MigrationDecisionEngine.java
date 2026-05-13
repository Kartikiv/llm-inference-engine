package com.example.router.migration;

import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;

import java.util.List;

/**
 * MELL-inspired rerouting decision engine.
 *
 * NOTE: MELL migration is only considered executable when the target replica
 * advertises backend KV-transfer support (for example a vLLM disaggregated
 * prefill deployment). Plain vLLM prefix caching is local to a serving process,
 * so it is not counted as executed cross-replica migration.
 *
 * When the primary replica's KV slots are under high pressure
 * (slotUtilization > KV_HIGH_THRESHOLD), evaluates whether re-routing to a
 * less-loaded replica is cheaper than waiting in queue on the primary.
 *
 * Cost model
 * ----------
 *   stay_cost    = estimated queue-wait ms on the primary
 *   reroute_cost = estimated re-prefill ms on the target
 *                  (reduced by prefix-cache hit fraction)
 *
 * Reroute iff stay_cost > reroute_cost AND a suitable target exists.
 */
public class MigrationDecisionEngine {

    /** Primary slot utilization above this triggers migration evaluation. */
    static final double KV_HIGH_THRESHOLD = 0.80;

    /** Only migrate to replicas with slot utilization below this. */
    static final double KV_LOW_THRESHOLD = 0.50;

    /**
     * Assumed average output tokens when the replica's decode stats are used
     * to estimate average service time. Configurable via
     * router.migration.default-output-tokens in application.yml.
     */
    private final int defaultOutputTokens;

    /**
     * Baseline prompt size (tokens) used to derive per-token prefill rate
     * from the replica's EWM prefill latency. This is a calibration constant,
     * not a hard limit — actual promptTokens from the request are used in the
     * reroute cost formula. Configurable via
     * router.migration.baseline-prompt-tokens in application.yml.
     */
    private final int baselinePromptTokens;

    public MigrationDecisionEngine() {
        this(100, 200);
    }

    public MigrationDecisionEngine(int defaultOutputTokens, int baselinePromptTokens) {
        this.defaultOutputTokens = defaultOutputTokens;
        this.baselinePromptTokens = baselinePromptTokens;
    }

    public record MigrationDecision(
            boolean shouldMigrate,
            ReplicaState target,
            double stayCostMs,
            double migrationCostMs
    ) {}

    /**
     * Evaluates whether migrating {@code request} from {@code primary} to a
     * less-loaded replica is beneficial.
     *
     * @param primary     the replica selected by the base routing strategy
     * @param allReplicas full healthy replica list (primary included)
     * @param request     the incoming inference request
     * @return decision record; {@code shouldMigrate=false} when primary has
     *         spare capacity or no suitable target exists
     */
    public MigrationDecision evaluate(ReplicaState primary,
                                       List<ReplicaState> allReplicas,
                                       InferenceRequest request) {
        // Fast path: primary has slot headroom — no migration needed.
        if (primary.getSlotUtilization() < KV_HIGH_THRESHOLD) {
            return new MigrationDecision(false, primary, 0, 0);
        }

        double stayCostMs = estimateQueueWaitMs(primary);

        ReplicaState bestTarget = null;
        double bestMigrationCost = Double.MAX_VALUE;

        for (ReplicaState candidate : allReplicas) {
            if (candidate.getId().equals(primary.getId())) continue;
            if (!candidate.isHealthy()) continue;
            if (candidate.getSlotUtilization() >= KV_LOW_THRESHOLD) continue;
            if (!candidate.isKvTransferEnabled()) continue;

            double cost = estimateKvTransferMs(candidate, request);
            if (cost < bestMigrationCost) {
                bestMigrationCost = cost;
                bestTarget = candidate;
            }
        }

        if (bestTarget == null) {
            // No replica has enough slack — stay on primary.
            return new MigrationDecision(false, primary, stayCostMs, Double.MAX_VALUE);
        }

        boolean shouldMigrate = stayCostMs > bestMigrationCost;
        return new MigrationDecision(shouldMigrate, bestTarget, stayCostMs, bestMigrationCost);
    }

    /**
     * Estimates how long this request would wait before it can be served on
     * the primary.
     *
     * Model: (queueDepth + activeRequests) / parallelism × avgServiceTimeMs
     * where avgServiceTimeMs ≈ ewmPrefillMs + ewmDecodeMs × defaultOutputTokens.
     */
    double estimateQueueWaitMs(ReplicaState r) {
        int outstanding = r.getQueueDepth() + (int) r.getActiveRequests().get();
        if (outstanding == 0) return 0;

        double avgServiceMs = r.getEwmPrefillMs()
                + r.getEwmDecodeMs() * defaultOutputTokens;
        int parallelism = Math.max(1, r.getRunningRequests());
        return (double) outstanding * avgServiceMs / parallelism;
    }

    /**
     * Estimates the cost of moving prefilled KV into a transfer-capable target.
     *
     * Model: promptTokens × prefillMsPerToken × transferRatio
     *
     * The transfer ratio is conservative: the router should only migrate when
     * waiting on the primary is materially worse than moving KV through the
     * backend connector. Real transfer is performed by the serving backend, not
     * by this Java process.
     */
    double estimateKvTransferMs(ReplicaState target, InferenceRequest request) {
        int promptTokens = Math.max(request.promptTokens(), 1);

        double prefillMsPerToken = target.getEwmPrefillMs()
                / Math.max(1.0, baselinePromptTokens);

        double transferRatio = 0.35;
        return prefillMsPerToken * promptTokens * transferRatio;
    }
}
