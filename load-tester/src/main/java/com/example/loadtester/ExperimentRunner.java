package com.example.loadtester;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Runs the four evaluation experiments and writes results to CSV.
 *
 * Output: results/experiment_<N>_<strategy>.csv
 *   columns: timestamp_ms, latency_ms, status, replica_id, cache_hit
 *
 * After running, feed the CSVs to the Python analysis script:
 *   python3 scripts/analyze.py results/
 *
 * Usage:
 *   java -jar load-tester.jar \
 *     --tester.mode=experiment \
 *     --tester.experiment=E1          # E1 | E2 | E3 | E4 | ALL
 *     --tester.runs-per-config=3      # repeat each for statistical significance
 */
public class ExperimentRunner {

    private static final Logger log = LoggerFactory.getLogger(ExperimentRunner.class);

    private static final String[] STRATEGIES = {"round-robin", "least-queue", "intelligent", "cache-affinity"};

    // E2: 80% of requests reuse these 20 prompts  →  tests cache affinity
    private static final String[] REPEAT_PROMPTS = {
        "Explain transformer attention", "What is the CAP theorem",
        "Describe virtual threads in Java", "How does PageRank work",
        "What is consistent hashing", "Explain backpropagation",
        "How does vLLM KV cache work", "Describe the RAFT protocol",
        "What is Little's Law", "How does ZGC work",
        "Explain the power-of-two choices", "What is a bloom filter",
        "Describe flash attention", "What is speculative decoding",
        "Explain MVCC in databases", "How does Kubernetes schedule pods",
        "What is the actor model", "Describe write-ahead logging",
        "What is a circuit breaker pattern", "Explain token bucket rate limiting"
    };
    private static final String[] RANDOM_PROMPTS;
    static {
        RANDOM_PROMPTS = new String[200];
        for (int i = 0; i < 200; i++)
            RANDOM_PROMPTS[i] = "Unique question number " + i + " about distributed systems and ML inference";
    }

    private final String targetUrl;
    private final int runsPerConfig;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ExperimentRunner(String targetUrl, int runsPerConfig) {
        this.targetUrl = targetUrl;
        this.runsPerConfig = runsPerConfig;
    }

    public void run(String experimentId) throws Exception {
        Files.createDirectories(Path.of("results"));
        switch (experimentId.toUpperCase()) {
            case "E1"  -> runE1();
            case "E2"  -> runE2();
            case "E3"  -> runE3();
            case "E4"  -> runE4();
            case "ALL" -> { runE1(); runE2(); runE3(); runE4(); }
            default    -> throw new IllegalArgumentException("Unknown experiment: " + experimentId);
        }
        System.out.println("\nAll results written to results/. Run: python3 scripts/analyze.py results/");
    }

    // ── E1: Increasing QPS (load ramp) ───────────────────────────────────────
    // Hypothesis: intelligent routing maintains lower p99 as load grows.
    private void runE1() throws Exception {
        System.out.println("\n=== E1: Load Ramp (50→100→200→400 rps) ===");
        int[] qpsLevels = {50, 100, 200, 400};
        for (String strategy : STRATEGIES) {
            for (int qps : qpsLevels) {
                for (int run = 1; run <= runsPerConfig; run++) {
                    String label = "E1_" + strategy + "_qps" + qps + "_run" + run;
                    System.out.printf("  Running %s...%n", label);
                    runExperiment(label, strategy, qps, 45, WorkloadType.UNIFORM, false);
                    Thread.sleep(3000);
                }
            }
        }
    }

    // ── E2: Repeat-user workload (cache affinity) ────────────────────────────
    // Hypothesis: cache-affinity strategy achieves higher KV-cache hit rate
    //             and lower prefill latency vs round-robin.
    private void runE2() throws Exception {
        System.out.println("\n=== E2: Repeat-User Workload (80% prompt reuse) ===");
        for (String strategy : STRATEGIES) {
            for (int run = 1; run <= runsPerConfig; run++) {
                String label = "E2_" + strategy + "_run" + run;
                System.out.printf("  Running %s...%n", label);
                runExperiment(label, strategy, 150, 60, WorkloadType.REPEAT_USER, false);
                Thread.sleep(3000);
            }
        }
    }

    // ── E3: Heterogeneous replicas ───────────────────────────────────────────
    // Hypothesis: intelligent routing sends proportionally fewer requests to
    //             the slow replica, reducing average latency.
    private void runE3() throws Exception {
        System.out.println("\n=== E3: Heterogeneous Replicas (replica-2 is 2×) ===");
        for (String strategy : STRATEGIES) {
            for (int run = 1; run <= runsPerConfig; run++) {
                String label = "E3_" + strategy + "_run" + run;
                System.out.printf("  Running %s...%n", label);
                runExperiment(label, strategy, 150, 60, WorkloadType.UNIFORM, true);
                Thread.sleep(3000);
            }
        }
    }

    // ── E4: Burst spike ──────────────────────────────────────────────────────
    // Hypothesis: admission control + hedging reduce spike-induced tail latency.
    private void runE4() throws Exception {
        System.out.println("\n=== E4: Burst Spike (50rps → 500rps for 10s → 50rps) ===");
        for (String strategy : STRATEGIES) {
            for (int run = 1; run <= runsPerConfig; run++) {
                String label = "E4_" + strategy + "_run" + run;
                System.out.printf("  Running %s...%n", label);
                runBurstExperiment(label, strategy);
                Thread.sleep(5000);
            }
        }
    }

    // ── Core experiment runner ────────────────────────────────────────────────

    private void runExperiment(String label, String strategy, int qps, int durationSecs,
                                WorkloadType workload, boolean trackReplica) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();

        List<String[]> rows = Collections.synchronizedList(new ArrayList<>());
        AtomicLong requestId = new AtomicLong(0);
        long endMs = System.currentTimeMillis() + (durationSecs * 1000L);
        long intervalNs = 1_000_000_000L / qps;
        long nextNs = System.nanoTime();

        List<CompletableFuture<Void>> futures = new ArrayList<>();
        while (System.currentTimeMillis() < endMs) {
            long now = System.nanoTime();
            if (now < nextNs) {
                long sleepNs = nextNs - now;
                Thread.sleep(sleepNs / 1_000_000, (int)(sleepNs % 1_000_000));
            }
            nextNs += intervalNs;

            long rid = requestId.incrementAndGet();
            String prompt = pickPrompt(workload, rid);
            long t0 = System.nanoTime();

            futures.add(client.sendAsync(buildRequest(strategy, prompt, rid),
                    HttpResponse.BodyHandlers.ofString())
                    .thenAccept(resp -> {
                        long latMs = (System.nanoTime() - t0) / 1_000_000;
                        String replicaId = "", cacheHit = "false";
                        if (resp.statusCode() == 200) {
                            try {
                                var node = objectMapper.readTree(resp.body());
                                replicaId = node.path("replicaId").asText("");
                                cacheHit  = String.valueOf(node.path("cacheHit").asBoolean(false));
                            } catch (Exception ignored) {}
                        }
                        rows.add(new String[]{
                            String.valueOf(System.currentTimeMillis()),
                            String.valueOf(latMs),
                            String.valueOf(resp.statusCode()),
                            replicaId,
                            cacheHit
                        });
                    })
                    .exceptionally(ex -> { rows.add(new String[]{
                        String.valueOf(System.currentTimeMillis()), "-1", "error", "", "false"
                    }); return null; }));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(120, TimeUnit.SECONDS);
        writeCsv(label, rows);
    }

    private void runBurstExperiment(String label, String strategy) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
        List<String[]> rows = Collections.synchronizedList(new ArrayList<>());
        AtomicLong rid = new AtomicLong(0);

        // Phase 1: 20s at 50 rps (baseline)
        sendPhase(client, strategy, 50, 20, rows, rid);
        // Phase 2: 10s at 500 rps (spike)
        sendPhase(client, strategy, 500, 10, rows, rid);
        // Phase 3: 20s at 50 rps (recovery)
        sendPhase(client, strategy, 50, 20, rows, rid);

        writeCsv(label, rows);
    }

    private void sendPhase(HttpClient client, String strategy, int qps, int secs,
                            List<String[]> rows, AtomicLong rid) throws Exception {
        long endMs = System.currentTimeMillis() + (secs * 1000L);
        long intervalNs = 1_000_000_000L / qps;
        long nextNs = System.nanoTime();
        List<CompletableFuture<Void>> futures = new ArrayList<>();

        while (System.currentTimeMillis() < endMs) {
            long now = System.nanoTime();
            if (now < nextNs) {
                long s = nextNs - now;
                Thread.sleep(s / 1_000_000, (int)(s % 1_000_000));
            }
            nextNs += intervalNs;
            long r = rid.incrementAndGet();
            long t0 = System.nanoTime();
            futures.add(client.sendAsync(buildRequest(strategy, pickPrompt(WorkloadType.UNIFORM, r), r),
                    HttpResponse.BodyHandlers.discarding())
                    .thenAccept(resp -> rows.add(new String[]{
                        String.valueOf(System.currentTimeMillis()),
                        String.valueOf((System.nanoTime() - t0) / 1_000_000),
                        String.valueOf(resp.statusCode()), "", "false"
                    }))
                    .exceptionally(ex -> { rows.add(new String[]{
                        String.valueOf(System.currentTimeMillis()), "-1", "error", "", "false"
                    }); return null; }));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(120, TimeUnit.SECONDS);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private String pickPrompt(WorkloadType workload, long requestId) {
        if (workload == WorkloadType.REPEAT_USER) {
            // 80% of requests use the 20 repeat prompts  →  forces cache pressure
            return requestId % 5 == 0
                    ? RANDOM_PROMPTS[(int)(requestId % RANDOM_PROMPTS.length)]
                    : REPEAT_PROMPTS[(int)(requestId % REPEAT_PROMPTS.length)];
        }
        return RANDOM_PROMPTS[(int)(requestId % RANDOM_PROMPTS.length)];
    }

    private HttpRequest buildRequest(String strategy, String prompt, long rid) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "requestId",       "exp-" + rid,
                "prompt",          prompt,
                "promptTokens",    50 + (int)(rid % 200),
                "maxOutputTokens", 32 + (int)(rid % 96),
                "strategy",        strategy
        ));
        return HttpRequest.newBuilder()
                .uri(URI.create(targetUrl + "/v1/generate"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private void writeCsv(String label, List<String[]> rows) throws IOException {
        Path path = Path.of("results", label + ".csv");
        try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(path))) {
            pw.println("timestamp_ms,latency_ms,status,replica_id,cache_hit");
            rows.forEach(r -> pw.println(String.join(",", r)));
        }
        long success = rows.stream().filter(r -> "200".equals(r[2])).count();
        List<Long> lats = rows.stream()
                .filter(r -> "200".equals(r[2]))
                .map(r -> Long.parseLong(r[1]))
                .sorted().toList();
        long p99 = lats.isEmpty() ? -1 : lats.get((int)(lats.size() * 0.99));
        System.out.printf("    → %s: n=%d success=%d p99=%dms  [%s]%n",
                label, rows.size(), success, p99, path);
    }

    enum WorkloadType { UNIFORM, REPEAT_USER }
}
