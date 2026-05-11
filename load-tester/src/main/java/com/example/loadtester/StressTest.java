package com.example.loadtester;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Simulates N concurrent users (default 1,000,000) all arriving at once.
 *
 * Each user:
 *  - Has a stable userId → deterministic prompt (so 10,000 users share each
 *    prompt, generating real KV-cache pressure on the affinity strategy)
 *  - Sends 1–3 requests with the same prompt (repeat-user session)
 *  - Is backed by a single virtual thread (cheap: ~200 bytes parked)
 *
 * The test deliberately induces every failure mode so you can observe:
 *   ✓ Graceful 503 shedding   (admission queue overflowed)
 *   ✓ 429 rate limiting       (per-IP token bucket)
 *   ✓ Circuit-breaker trips   (via /v1/replicas circuit state)
 *   ✓ Hedged requests         (slow replica picked, hedge fires)
 *   ✓ Intelligent vs round-robin p99 gap under saturation
 *
 * Usage (run after starting router + 3 replicas):
 *   java -Xmx5g -jar load-tester.jar \
 *        --spring.main.web-application-type=none \
 *        --tester.mode=stress \
 *        --tester.total-users=1000000 \
 *        --tester.strategy=intelligent \
 *        --tester.target-url=http://localhost:8080
 *
 * Or compare both strategies back-to-back:
 *   --tester.strategy=compare
 */
public class StressTest {

    // ── Prompt corpus: 100 templates × 10,000 users each = 10K cache reuse ──
    private static final String[] PROMPTS = {
        "Explain transformer attention mechanisms in detail",
        "Write a merge sort implementation in Python",
        "What is the difference between HTTP/1.1 and HTTP/2?",
        "Describe the CAP theorem with a concrete example",
        "How does backpropagation work in neural networks?",
        "What is consistent hashing and why is it used?",
        "Explain Java virtual threads vs platform threads",
        "Write a SQL query for top-5 revenue customers",
        "Describe the PageRank algorithm",
        "How does a B-tree index work in databases?",
        "What is the difference between TCP and UDP?",
        "Explain RAFT consensus protocol",
        "How does Docker differ from a virtual machine?",
        "What is a bloom filter and what is it used for?",
        "Describe gradient descent and its variants",
        "How does Kubernetes manage container scheduling?",
        "Explain the actor model of concurrency",
        "What is tail latency and why does it matter?",
        "Describe the design of a distributed key-value store",
        "How does Git store objects internally?",
        "Explain lock-free data structures",
        "What is the difference between strong and eventual consistency?",
        "Describe the two-phase commit protocol",
        "How does JVM JIT compilation work?",
        "Explain write-ahead logging in databases",
        "What is a Merkle tree and where is it used?",
        "Describe the design of Apache Kafka",
        "How does a load balancer detect unhealthy backends?",
        "What is MVCC in database systems?",
        "Explain how TLS handshake works",
        "What is the difference between process and thread?",
        "Describe the design of the Linux page cache",
        "How does React's virtual DOM diffing work?",
        "What is a circuit breaker pattern and when do you use it?",
        "Explain the difference between BFS and DFS",
        "How do language models generate text token-by-token?",
        "What is KV-cache in transformer inference?",
        "Describe speculative decoding in LLM serving",
        "How does continuous batching work in vLLM?",
        "What is PagedAttention and why was it invented?",
        "Explain the difference between prefill and decode phases",
        "What is tensor parallelism in LLM inference?",
        "Describe how flash attention reduces memory bandwidth",
        "What is quantization in the context of LLMs?",
        "How does RLHF work to align language models?",
        "Explain the transformer decoder architecture",
        "What is beam search and why is it expensive?",
        "How do mixture-of-experts models route tokens?",
        "Describe how retrieval-augmented generation works",
        "What is the difference between SFT and RLHF?",
        "Explain positional encoding in transformers",
        "What is multi-head attention?",
        "Describe the architecture of GPT-4",
        "How does chain-of-thought prompting improve reasoning?",
        "What is in-context learning in LLMs?",
        "Explain the difference between GPT and BERT",
        "What is the MMLU benchmark?",
        "Describe how tokenizers work (BPE, WordPiece)",
        "What is prefix caching in LLM inference?",
        "How does dynamic batching work in TensorRT-LLM?",
        "Explain the power-of-two choices algorithm",
        "What is exponential weighted moving average?",
        "Describe hedging in distributed systems",
        "How does a token bucket rate limiter work?",
        "What is the difference between p50, p95, p99 latency?",
        "Explain Amdahl's Law",
        "What is Little's Law in queuing theory?",
        "Describe the M/M/1 queue model",
        "How does backpressure work in reactive systems?",
        "What is a bulkhead pattern?",
        "Explain the saga pattern for distributed transactions",
        "What is CQRS architecture?",
        "Describe event sourcing",
        "How does a write-through cache differ from write-back?",
        "What is memory-mapped I/O?",
        "Explain copy-on-write semantics",
        "What is a futex in Linux?",
        "Describe work-stealing schedulers",
        "How does Go's goroutine scheduler work?",
        "What is structured concurrency?",
        "Explain the difference between coroutines and threads",
        "What is cooperative vs preemptive multitasking?",
        "Describe how a JVM garbage collector works",
        "What is ZGC and why is it suitable for low-latency apps?",
        "Explain generational hypothesis in GC",
        "What is NUMA and why does it matter for performance?",
        "Describe cache coherency protocols (MESI)",
        "What is false sharing and how do you avoid it?",
        "Explain the memory model in Java",
        "What is a happens-before relationship?",
        "Describe the compare-and-swap CPU instruction",
        "How does an atomic counter differ from a synchronized counter?",
        "What is lock striping?",
        "Explain the ABA problem in lock-free programming",
        "What is a read-copy-update (RCU) mechanism?",
        "Describe the differences between Prometheus and Grafana",
        "What metrics matter most for an LLM inference server?",
        "Explain SLO, SLA, and error budgets",
        "What is a flame graph?",
        "Describe distributed tracing with OpenTelemetry"
    };

    private static final int PROMPT_COUNT = PROMPTS.length; // 100

    private final String targetUrl;
    private final int totalUsers;
    private final String strategy;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // ── Outcome counters (updated from millions of virtual threads) ──────────
    private final LongAdder success     = new LongAdder();
    private final LongAdder rejected503 = new LongAdder();
    private final LongAdder rateLim429  = new LongAdder();
    private final LongAdder errors      = new LongAdder();
    private final LongAdder timeouts    = new LongAdder();
    private final LongAdder submitted   = new LongAdder();
    private final LongAdder completed   = new LongAdder();

    // Latency histogram buckets (ms): <50, <100, <250, <500, <1000, <2000, ≥2000
    private final LongAdder[] latencyBuckets = new LongAdder[7];
    private final ConcurrentLinkedQueue<Long> sampleLatencies = new ConcurrentLinkedQueue<>();
    private static final int MAX_LATENCY_SAMPLES = 200_000;

    // Sliding window: successes per second (last 60 s)
    private final AtomicLong[] successPerSecond = new AtomicLong[120];
    private volatile long testStartMs;

    public StressTest(String targetUrl, int totalUsers, String strategy) {
        this.targetUrl = targetUrl;
        this.totalUsers = totalUsers;
        this.strategy   = strategy;
        for (int i = 0; i < latencyBuckets.length; i++) latencyBuckets[i] = new LongAdder();
        for (int i = 0; i < successPerSecond.length; i++) successPerSecond[i] = new AtomicLong();
    }

    public void run() throws Exception {
        System.out.printf("%n╔══════════════════════════════════════════════════════════════╗%n");
        System.out.printf("║  🚀 STRESS TEST — %,d concurrent users — strategy: %-12s ║%n",
                totalUsers, strategy);
        System.out.printf("╚══════════════════════════════════════════════════════════════╝%n%n");

        // One shared HttpClient — it manages the connection pool internally.
        // With virtual threads, I/O blocks unmount the carrier — no OS thread wasted.
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_2)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();

        ExecutorService vte = Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch startGun = new CountDownLatch(1);  // all threads wait for GO
        CountDownLatch doneLatch = new CountDownLatch(totalUsers);

        testStartMs = System.currentTimeMillis();

        // ── Submit all N user tasks ─────────────────────────────────────────
        System.out.printf("Submitting %,d virtual threads...%n", totalUsers);
        long submitStart = System.nanoTime();
        for (int userId = 0; userId < totalUsers; userId++) {
            final int uid = userId;
            vte.submit(() -> {
                try {
                    startGun.await();  // park until GO — all threads truly simultaneous
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    doneLatch.countDown();
                    return;
                }
                runUserSession(uid, httpClient);
                doneLatch.countDown();
            });
        }
        double submitMs = (System.nanoTime() - submitStart) / 1_000_000.0;
        System.out.printf("All %,d threads parked and ready in %.0f ms%n%n", totalUsers, submitMs);

        // ── Start live dashboard thread ─────────────────────────────────────
        Thread dashboard = Thread.ofVirtual().start(() -> liveDashboard(doneLatch));

        // ── FIRE! ────────────────────────────────────────────────────────────
        System.out.println("▶  FIRING all threads simultaneously...\n");
        testStartMs = System.currentTimeMillis();
        startGun.countDown();

        // Wait for all users to complete
        doneLatch.await();
        vte.shutdown();

        // Final sleep to let dashboard print last tick
        Thread.sleep(1200);
        dashboard.interrupt();

        printFinalReport();
    }

    // ── User session: send 1–3 requests with the same prompt (cache reuse) ──
    private void runUserSession(int userId, HttpClient client) {
        String prompt = PROMPTS[userId % PROMPT_COUNT];
        int requestsInSession = 1 + (userId % 3);  // 1, 2, or 3 requests

        for (int req = 0; req < requestsInSession; req++) {
            submitted.increment();
            long t0 = System.nanoTime();
            int status = sendRequest(client, prompt, userId);
            long latMs = (System.nanoTime() - t0) / 1_000_000L;

            recordOutcome(status, latMs);
            completed.increment();

            // Brief think time between session requests (simulates typing)
            if (req < requestsInSession - 1) {
                try { Thread.sleep(50 + (userId % 200)); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); return;
                }
            }
        }
    }

    private int sendRequest(HttpClient client, String prompt, int userId) {
        try {
            String body = objectMapper.writeValueAsString(Map.of(
                    "requestId",      "stress-" + userId + "-" + Thread.currentThread().threadId(),
                    "prompt",         prompt,
                    "promptTokens",   50 + (userId % 450),
                    "maxOutputTokens",32 + (userId % 96),
                    "strategy",       strategy
            ));
            HttpResponse<Void> resp = client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(targetUrl + "/v1/generate"))
                            .header("Content-Type", "application/json")
                            .header("X-Real-IP", "10.0." + (userId / 65536) + "." + (userId % 256))
                            .timeout(Duration.ofSeconds(60))
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.discarding()
            );
            return resp.statusCode();
        } catch (java.net.http.HttpTimeoutException e) {
            timeouts.increment();
            return -1;
        } catch (Exception e) {
            return -2;
        }
    }

    private void recordOutcome(int status, long latMs) {
        long elapsedSec = (System.currentTimeMillis() - testStartMs) / 1000;
        switch (status) {
            case 200 -> {
                success.increment();
                recordLatency(latMs);
                if (elapsedSec < successPerSecond.length)
                    successPerSecond[(int) elapsedSec].incrementAndGet();
            }
            case 429 -> rateLim429.increment();
            case 503 -> rejected503.increment();
            case -1  -> {} // already counted as timeout
            default  -> errors.increment();
        }
    }

    private void recordLatency(long ms) {
        int bucket = ms < 50 ? 0 : ms < 100 ? 1 : ms < 250 ? 2 :
                     ms < 500 ? 3 : ms < 1000 ? 4 : ms < 2000 ? 5 : 6;
        latencyBuckets[bucket].increment();
        if (sampleLatencies.size() < MAX_LATENCY_SAMPLES) sampleLatencies.offer(ms);
    }

    // ── Live dashboard ───────────────────────────────────────────────────────
    private void liveDashboard(CountDownLatch done) {
        long prev200 = 0, prev503 = 0, prev429 = 0;
        while (done.getCount() > 0 && !Thread.currentThread().isInterrupted()) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }

            long s = success.sum(), r503 = rejected503.sum(), r429 = rateLim429.sum();
            long err = errors.sum() + timeouts.sum();
            long comp = completed.sum(), sub = submitted.sum();
            long total = comp > 0 ? comp : 1;

            long delta200 = s - prev200, delta503 = r503 - prev503, delta429 = r429 - prev429;
            prev200 = s; prev503 = r503; prev429 = r429;

            double elapsed = (System.currentTimeMillis() - testStartMs) / 1000.0;
            double pct = 100.0 * comp / totalUsers;

            System.out.printf(
                "  t=%5.1fs │ done=%,8d (%4.1f%%) │ ✓ %,7d (+%,5d/s) │ 503 %,6d (+%,4d/s) │ 429 %,6d │ err %,5d%n",
                elapsed, comp, pct, s, delta200, r503, delta503, r429, err);
        }
    }

    // ── Final report ─────────────────────────────────────────────────────────
    private void printFinalReport() {
        double totalSec = (System.currentTimeMillis() - testStartMs) / 1000.0;
        long total = submitted.sum();
        long s = success.sum();

        System.out.println();
        System.out.println("╔══════════════════════════════════════════════════════════════════╗");
        System.out.printf ("║  FINAL REPORT — %,d users — strategy: %-24s ║%n", totalUsers, strategy);
        System.out.println("╠══════════════════════════════════════════════════════════════════╣");
        System.out.printf ("║  Duration         : %5.1f s%n", totalSec);
        System.out.printf ("║  Total requests   : %,d%n", total);
        System.out.printf ("║  Successes (200)  : %,d  (%.1f%%)%n", s, pct(s, total));
        System.out.printf ("║  Shed (503)       : %,d  (%.1f%%)  ← admission control working%n",
                rejected503.sum(), pct(rejected503.sum(), total));
        System.out.printf ("║  Rate-lim (429)   : %,d  (%.1f%%)%n",
                rateLim429.sum(), pct(rateLim429.sum(), total));
        System.out.printf ("║  Errors/timeouts  : %,d  (%.1f%%)%n",
                errors.sum() + timeouts.sum(), pct(errors.sum() + timeouts.sum(), total));
        System.out.printf ("║  Peak throughput  : %.0f rps%n", peakThroughput());
        System.out.printf ("║  Avg throughput   : %.0f rps%n", s / totalSec);
        System.out.println("╠══════════════════════════════════════════════════════════════════╣");
        System.out.println("║  LATENCY HISTOGRAM (successful requests only)                    ║");
        printHistogram();
        System.out.println("╠══════════════════════════════════════════════════════════════════╣");
        long[] pcts = percentiles(50, 90, 95, 99, 999);
        System.out.printf ("║  p50=%dms  p90=%dms  p95=%dms  p99=%dms  p99.9=%dms%n",
                pcts[0], pcts[1], pcts[2], pcts[3], pcts[4]);
        System.out.println("╠══════════════════════════════════════════════════════════════════╣");
        System.out.println("║  THROUGHPUT OVER TIME (successes/s)                              ║");
        printThroughputBar();
        System.out.println("╚══════════════════════════════════════════════════════════════════╝");
    }

    private void printHistogram() {
        String[] labels = {"<50ms ", "<100ms", "<250ms", "<500ms", "<1s   ", "<2s   ", ">=2s  "};
        long total = success.sum();
        if (total == 0) { System.out.println("║  (no successful requests)"); return; }
        for (int i = 0; i < labels.length; i++) {
            long v = latencyBuckets[i].sum();
            int bars = (int)(40.0 * v / total);
            System.out.printf("║  %s │%-40s│ %,d (%.1f%%)%n",
                    labels[i], "█".repeat(bars), v, pct(v, total));
        }
    }

    private void printThroughputBar() {
        long maxS = Arrays.stream(successPerSecond).mapToLong(AtomicLong::get).max().orElse(1);
        int printUntil = 0;
        for (int i = successPerSecond.length - 1; i >= 0; i--) {
            if (successPerSecond[i].get() > 0) { printUntil = i; break; }
        }
        for (int i = 0; i <= Math.min(printUntil, 59); i++) {
            long v = successPerSecond[i].get();
            int bars = maxS > 0 ? (int)(30.0 * v / maxS) : 0;
            System.out.printf("║  t=%2ds │%-30s│ %,d rps%n", i, "▓".repeat(bars), v);
        }
    }

    private double peakThroughput() {
        return Arrays.stream(successPerSecond).mapToLong(AtomicLong::get).max().orElse(0);
    }

    private long[] percentiles(int... percs) {
        List<Long> sorted = new ArrayList<>(sampleLatencies);
        Collections.sort(sorted);
        if (sorted.isEmpty()) return new long[percs.length];
        long[] result = new long[percs.length];
        for (int i = 0; i < percs.length; i++) {
            double rank = percs[i] / 1000.0;  // p999 → 0.999
            int idx = (int) Math.min(Math.ceil(rank * sorted.size()) - 1, sorted.size() - 1);
            result[i] = sorted.get(Math.max(0, idx));
        }
        return result;
    }

    private static double pct(long part, long total) {
        return total == 0 ? 0 : 100.0 * part / total;
    }
}