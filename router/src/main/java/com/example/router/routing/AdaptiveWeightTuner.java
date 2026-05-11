package com.example.router.routing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Collects (predicted, actual) latency pairs from completed requests and
 * updates the scoring weights every 60 s using exponential-weighted-mean
 * smoothing on the prediction error ratio.
 *
 * Rationale: EWM smoothing is chosen over full SGD because it has no
 * learning-rate hyperparameter and converges stably for online updates.
 *
 * Research logging: each epoch appends one row to results/convergence.csv so
 * the weight-convergence curve can be plotted in analyze.py.
 */
@Component
public class AdaptiveWeightTuner {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveWeightTuner.class);

    private static final double EWM_ALPHA = 0.3;   // smoothing factor for ratio update
    private static final double SCALE_FACTOR = 0.2; // max weight change per epoch (20%)
    private static final double MEM_THRESHOLD = 0.80;

    @Value("${router.convergence-log:results/convergence.csv}")
    private String convergenceLogPath;

    // Current best estimate of weights — replaced atomically each epoch
    private final AtomicReference<AdaptiveWeights> weights =
            new AtomicReference<>(AdaptiveWeights.defaults());

    // Ring-buffer of recent observations (predicted, actual)
    private final ConcurrentLinkedQueue<double[]> observations = new ConcurrentLinkedQueue<>();
    private static final int MAX_OBSERVATIONS = 10_000;

    private final AtomicInteger epoch = new AtomicInteger(0);
    private final AtomicLong startTimeMs = new AtomicLong(0);

    // Running EWM of per-request absolute error (|actual - predicted|) — for MAE metric
    private volatile double ewmMaeMs = 0.0;

    @PostConstruct
    public void init() throws IOException {
        startTimeMs.set(System.currentTimeMillis());
        Path path = Path.of(convergenceLogPath);
        Files.createDirectories(path.getParent());
        // Write header only if file doesn't exist yet
        if (!Files.exists(path)) {
            try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(path,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
                pw.println("epoch,elapsed_s,n_obs,avg_ratio,correction,mae_ms," +
                           "w_queue,w_prompt,w_prefill_ewm,w_output,w_mem,affinity_bonus");
            }
        }
    }

    public AdaptiveWeights getWeights() {
        return weights.get();
    }

    public double getMemThreshold() {
        return MEM_THRESHOLD;
    }

    /**
     * Called by AsyncProxyClient after each completed request.
     * Also maintains a running EWM of |actual - predicted| for the MAE metric.
     */
    public void recordObservation(double predictedMs, double actualMs) {
        if (observations.size() < MAX_OBSERVATIONS) {
            observations.offer(new double[]{predictedMs, actualMs});
        }
        // Running EWM MAE (lock-free approximation — occasional data races are acceptable)
        double absErr = Math.abs(actualMs - predictedMs);
        ewmMaeMs = ewmMaeMs == 0.0 ? absErr : 0.1 * absErr + 0.9 * ewmMaeMs;
    }

    @Scheduled(fixedDelay = 60_000)
    public void tune() {
        if (observations.isEmpty()) return;

        // Drain current batch
        double sumRatio = 0;
        int count = 0;
        while (!observations.isEmpty()) {
            double[] obs = observations.poll();
            if (obs == null || obs[0] <= 0) continue;
            sumRatio += obs[1] / obs[0];  // actual / predicted
            count++;
        }
        if (count == 0) return;

        double avgRatio = sumRatio / count;
        // Proportional correction via EWM ratio scaling (not gradient-based optimization).
        // avgRatio > 1 → we're underestimating → scale weights up
        // avgRatio < 1 → we're overestimating → scale weights down
        // Clamp correction to [1 - SCALE_FACTOR, 1 + SCALE_FACTOR]
        double correction = 1.0 + EWM_ALPHA * (avgRatio - 1.0);
        correction = Math.max(1.0 - SCALE_FACTOR, Math.min(1.0 + SCALE_FACTOR, correction));

        AdaptiveWeights prev = weights.get();
        AdaptiveWeights next = new AdaptiveWeights(
                prev.wQueue() * correction,
                prev.wPrompt() * correction,
                prev.wPrefillEwm(),    // EWM prefill is already a signal, not a weight
                prev.wOutput() * correction,
                prev.wMem(),           // memory penalty is a hard flag, keep stable
                prev.affinityBonus(),  // affinity bonus is heuristic, keep stable
                prev.wCacheTokens()    // cache-token bonus tracks replica warmth, keep stable
        );
        weights.set(next);

        int ep = epoch.incrementAndGet();
        double elapsedS = (System.currentTimeMillis() - startTimeMs.get()) / 1000.0;
        double maeSnapshot = ewmMaeMs;

        log.info("AdaptiveWeightTuner: epoch={} n={} avgRatio={} correction={} mae_ms={} wQueue={} wPrompt={} wOutput={}",
                ep, count,
                String.format("%.3f", avgRatio),
                String.format("%.3f", correction),
                String.format("%.1f", maeSnapshot),
                String.format("%.1f", next.wQueue()),
                String.format("%.3f", next.wPrompt()),
                String.format("%.2f", next.wOutput()));

        appendConvergenceRow(ep, elapsedS, count, avgRatio, correction, maeSnapshot, next);
    }

    private void appendConvergenceRow(int ep, double elapsedS, int n, double avgRatio,
                                      double correction, double maeMs, AdaptiveWeights w) {
        try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(
                Path.of(convergenceLogPath),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
            pw.printf("%d,%.1f,%d,%.4f,%.4f,%.2f,%.4f,%.6f,%.4f,%.4f,%.1f,%.1f%n",
                    ep, elapsedS, n, avgRatio, correction, maeMs,
                    w.wQueue(), w.wPrompt(), w.wPrefillEwm(),
                    w.wOutput(), w.wMem(), w.affinityBonus());
        } catch (IOException e) {
            log.warn("Could not write convergence log: {}", e.getMessage());
        }
    }
}
