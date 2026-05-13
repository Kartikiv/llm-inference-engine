package com.example.router.routing.strategies;

import com.example.router.migration.MigrationDecisionEngine;
import com.example.router.migration.MigrationDecisionEngine.MigrationDecision;
import com.example.router.model.InferenceRequest;
import com.example.router.replica.ReplicaState;
import com.example.router.routing.AdaptiveWeightTuner;
import com.example.router.routing.RoutingStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * MELL-inspired routing strategy (Memory-Efficient LLM serving).
 *
 * Primary selection uses IntelligentStrategy's scoring formula (queue depth,
 * prefill EWM, KV cache pressure, output tokens).  After selecting a primary,
 * a cost-benefit check determines whether migrating the request to a less-loaded
 * replica is cheaper than waiting in queue on the primary.
 *
 * Migration is only counted as executed after the router's KV coordinator
 * successfully exports a source slot and restores it into the target.
 *
 * Migration triggers when:
 *   1. primary.slotUtilization > KV_HIGH_THRESHOLD (0.80)
 *   2. A target with slotUtilization < KV_LOW_THRESHOLD (0.50) exists
 *   3. estimatedQueueWait > estimatedReprefillCost on target
 *
 * Counters (migrationsEvaluated, migrationsExecuted, estimatedSavedMs) are
 * exposed via GET /v1/admin/mell/stats for observability.
 */
public class MELLStrategy implements RoutingStrategy {

    private static final Logger log = LoggerFactory.getLogger(MELLStrategy.class);

    private final IntelligentStrategy baseStrategy;
    private final MigrationDecisionEngine migrationEngine;

    private final AtomicLong migrationsEvaluated = new AtomicLong(0);
    private final AtomicLong migrationsExecuted  = new AtomicLong(0);
    private final DoubleAdder estimatedSavedMs   = new DoubleAdder();

    public MELLStrategy(AdaptiveWeightTuner weightTuner,
                        MigrationDecisionEngine migrationEngine) {
        this.baseStrategy    = new IntelligentStrategy(weightTuner);
        this.migrationEngine = migrationEngine;
    }

    @Override
    public String name() { return "mell"; }

    @Override
    public ReplicaState select(List<ReplicaState> replicas, InferenceRequest request) {
        Selection selection = selectWithDecision(replicas, request);
        if (selection.decision().shouldMigrate()) {
            recordMigrationDecision(selection.decision(), true);
            return selection.target();
        }
        recordMigrationDecision(selection.decision(), false);
        return selection.primary();
    }

    public Selection selectWithDecision(List<ReplicaState> replicas, InferenceRequest request) {
        ReplicaState primary = baseStrategy.select(replicas, request);
        MigrationDecision decision = migrationEngine.evaluate(primary, replicas, request);
        return new Selection(primary, decision.shouldMigrate() ? decision.target() : primary, decision);
    }

    public void recordMigrationDecision(MigrationDecision decision, boolean executed) {
        if (decision.shouldMigrate()) {
            migrationsEvaluated.incrementAndGet();
            double saved = decision.stayCostMs() - decision.migrationCostMs();
            if (executed) {
                migrationsExecuted.incrementAndGet();
                estimatedSavedMs.add(saved);
                log.info("MELL KV migration executed via {} target={} savedEst={}ms",
                        decision.target().getKvTransferBackend(), decision.target().getId(), Math.round(saved));
            } else {
                log.debug("MELL migration candidate not executed target={} stayCost={:.0f}ms migrationCost={:.0f}ms",
                        decision.target().getId(), decision.stayCostMs(), decision.migrationCostMs());
            }
        } else if (decision.stayCostMs() > 0) {
            migrationsEvaluated.incrementAndGet();
            log.debug("MELL no-migrate: target={} (stayCost={:.0f}ms migrationCost={:.0f}ms)",
                    decision.target().getId(), decision.stayCostMs(), decision.migrationCostMs());
        }
    }

    public record Selection(ReplicaState primary, ReplicaState target, MigrationDecision decision) {}

    public long getMigrationsEvaluated() { return migrationsEvaluated.get(); }
    public long getMigrationsExecuted()  { return migrationsExecuted.get(); }
    public double getEstimatedSavedMs()  { return estimatedSavedMs.sum(); }
}
