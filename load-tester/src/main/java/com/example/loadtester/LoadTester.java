package com.example.loadtester;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Virtual-thread load generator for baseline routing strategy comparisons.
 *
 * Usage (after mvn package):
 *   java -jar load-tester.jar \
 *     --tester.target-url=http://localhost:8080 \
 *     --tester.target-qps=200 \
 *     --tester.duration-seconds=60 \
 *     --tester.strategy=intelligent
 *
 * Outputs:
 *   - Live progress every 5 s
 *   - Final report: p50, p95, p99, throughput, error rate per strategy
 */
@Component
public class LoadTester implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(LoadTester.class);

    @Value("${tester.target-url:http://localhost:8080}")
    private String targetUrl;

    @Value("${tester.target-qps:100}")
    private int targetQps;

    @Value("${tester.duration-seconds:60}")
    private int durationSeconds;

    @Value("${tester.strategy:all}")
    private String strategyMode;  // "all" runs the built-in baseline set sequentially; or specify one

    @Value("${tester.warmup-seconds:5}")
    private int warmupSeconds;

    @Value("${tester.ramp-up-seconds:5}")
    private int rampUpSeconds;

    private static final String[] STRATEGIES = {"round-robin", "least-queue", "intelligent", "cache-affinity"};

    private static final String[] PROMPT_TEMPLATES = {
            "Explain the concept of transformer attention in simple terms.",
            "Write a Python function that sorts a list of integers using merge sort.",
            "What are the main differences between HTTP/1.1 and HTTP/2?",
            "Summarize the key ideas in the paper 'Attention Is All You Need'.",
            "Describe how a virtual thread differs from a platform thread in Java 21.",
            "What is the PageRank algorithm and how does Google use it?",
            "Explain the CAP theorem with a real-world example.",
            "Write a SQL query to find the top 5 customers by revenue in the last 30 days.",
            "How does a neural network learn? Explain backpropagation.",
            "What is consistent hashing and why is it used in distributed systems?"
    };

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${tester.mode:benchmark}")
    private String mode;  // "benchmark" | "stress" | "compare-stress" | "experiment"

    @Value("${tester.total-users:1000000}")
    private int totalUsers;

    @Value("${tester.experiment:ALL}")
    private String experiment;  // E1 | E2 | E3 | E4 | ALL

    @Value("${tester.runs-per-config:3}")
    private int runsPerConfig;

    @Override
    public void run(String... args) throws Exception {
        switch (mode) {
            case "stress" -> new StressTest(targetUrl, totalUsers, strategyMode).run();
            case "compare-stress" -> {
                for (String s : new String[]{"round-robin", "intelligent", "cache-affinity"}) {
                    System.out.printf("%n>>> Strategy: %s%n", s);
                    new StressTest(targetUrl, totalUsers, s).run();
                    Thread.sleep(5000);
                }
            }
            case "experiment" -> new ExperimentRunner(targetUrl, runsPerConfig).run(experiment);
            default -> {
                if ("all".equals(strategyMode)) {
                    runAllStrategies();
                } else {
                    StrategyResult result = runStrategy(strategyMode, durationSeconds);
                    printReport(Collections.singletonList(result));
                }
            }
        }
        System.exit(0);
    }

    private void runAllStrategies() throws Exception {
        log.info("Running comparison across the built-in baseline strategies: {}s each at {}qps",
                durationSeconds, targetQps);
        List<StrategyResult> results = new ArrayList<>();
        for (String strategy : STRATEGIES) {
            log.info("\n=== Strategy: {} ===", strategy);
            results.add(runStrategy(strategy, durationSeconds));
            Thread.sleep(3000); // cool-down between runs
        }
        printReport(results);
    }

    private StrategyResult runStrategy(String strategy, int durationSecs) throws Exception {
        LongAdder successes = new LongAdder();
        LongAdder errors = new LongAdder();
        LongAdder rateLimited = new LongAdder();
        ConcurrentLinkedQueue<Long> latenciesMs = new ConcurrentLinkedQueue<>();
        AtomicLong requestsSent = new AtomicLong(0);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_2)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();

        long testStartMs = System.currentTimeMillis();
        long testEndMs = testStartMs + (durationSecs * 1000L);

        // Token-bucket for QPS control
        long intervalNs = 1_000_000_000L / targetQps;  // ns between requests
        long nextSendNs = System.nanoTime();

        // Progress reporter
        ScheduledExecutorService progress = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().factory());
        progress.scheduleAtFixedRate(() -> {
            double elapsed = (System.currentTimeMillis() - testStartMs) / 1000.0;
            log.info("[{}] {}s: sent={} ok={} err={} rl={}",
                    strategy, String.format("%.0f", elapsed),
                    requestsSent.get(), successes.sum(), errors.sum(), rateLimited.sum());
        }, 5, 5, TimeUnit.SECONDS);

        List<CompletableFuture<Void>> futures = new ArrayList<>();

        while (System.currentTimeMillis() < testEndMs) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                long sleepNs = nextSendNs - now;
                if (sleepNs > 0) Thread.sleep(sleepNs / 1_000_000, (int)(sleepNs % 1_000_000));
            }
            nextSendNs += intervalNs;

            requestsSent.incrementAndGet();
            String prompt = PROMPT_TEMPLATES[(int)(requestsSent.get() % PROMPT_TEMPLATES.length)];
            // Mix prompt sizes
            int promptTokens = 50 + (int)(requestsSent.get() % 450);  // 50–500 tokens
            int maxOutput = 64 + (int)(requestsSent.get() % 192);     // 64–256 tokens

            String requestBody = objectMapper.writeValueAsString(Map.of(
                    "requestId", UUID.randomUUID().toString(),
                    "prompt", prompt,
                    "promptTokens", promptTokens,
                    "maxOutputTokens", maxOutput,
                    "strategy", strategy
            ));

            long reqStart = System.nanoTime();
            CompletableFuture<Void> f = client.sendAsync(
                    HttpRequest.newBuilder()
                            .uri(URI.create(targetUrl + "/v1/generate"))
                            .header("Content-Type", "application/json")
                            .timeout(Duration.ofSeconds(35))
                            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                            .build(),
                    HttpResponse.BodyHandlers.discarding()
            ).thenAccept(resp -> {
                long latencyMs = (System.nanoTime() - reqStart) / 1_000_000;
                if (resp.statusCode() == 200) {
                    successes.increment();
                    latenciesMs.offer(latencyMs);
                } else if (resp.statusCode() == 429) {
                    rateLimited.increment();
                } else {
                    errors.increment();
                }
            }).exceptionally(ex -> {
                errors.increment();
                return null;
            });
            futures.add(f);
        }

        // Wait for in-flight requests
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .get(60, TimeUnit.SECONDS);
        progress.shutdown();

        double totalSecs = (System.currentTimeMillis() - testStartMs) / 1000.0;
        return new StrategyResult(strategy, successes.sum(), errors.sum(), rateLimited.sum(),
                requestsSent.get(), totalSecs, new ArrayList<>(latenciesMs));
    }

    private void printReport(List<StrategyResult> results) {
        System.out.println("\n");
        System.out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        System.out.println("║               LOAD TEST RESULTS — LLM Intelligent Router                    ║");
        System.out.println("╠═══════════════╦════════╦═══════╦═══════╦════════╦════════╦════════╦════════╣");
        System.out.println("║ Strategy      ║  Sent  ║  OK   ║  Err  ║  RL   ║  p50   ║  p95   ║  p99   ║");
        System.out.println("╠═══════════════╬════════╬═══════╬═══════╬════════╬════════╬════════╬════════╣");
        for (StrategyResult r : results) {
            long[] p = percentiles(r.latencies(), 50, 95, 99);
            System.out.printf("║ %-13s ║ %6d ║ %5d ║ %5d ║ %6d ║ %5dms ║ %5dms ║ %5dms ║%n",
                    r.strategy(), r.sent(), r.successes(), r.errors(), r.rateLimited(),
                    p[0], p[1], p[2]);
        }
        System.out.println("╚═══════════════╩════════╩═══════╩═══════╩════════╩════════╩════════╩════════╝");
        System.out.println();
        for (StrategyResult r : results) {
            double throughput = r.successes() / r.totalSecs();
            double errorRate = r.sent() > 0 ? (100.0 * r.errors() / r.sent()) : 0;
            System.out.printf("  %-14s  throughput=%.1f rps  error_rate=%.1f%%%n",
                    r.strategy(), throughput, errorRate);
        }
        System.out.println();
    }

    private long[] percentiles(List<Long> values, int... percentiles) {
        if (values.isEmpty()) return new long[percentiles.length];
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        long[] result = new long[percentiles.length];
        for (int i = 0; i < percentiles.length; i++) {
            int idx = (int) Math.ceil(percentiles[i] / 100.0 * sorted.size()) - 1;
            result[i] = sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
        }
        return result;
    }

    private record StrategyResult(
            String strategy, long successes, long errors, long rateLimited,
            long sent, double totalSecs, List<Long> latencies
    ) {}
}
