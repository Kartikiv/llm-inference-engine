package com.example.router.experiment;

import com.example.router.experiment.ExperimentModels.*;
import com.example.router.model.InferenceRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Service
public class ExperimentService {

    private static final Logger log = LoggerFactory.getLogger(ExperimentService.class);

    private static final List<String> DEFAULT_STRATEGIES = List.of(
            "round-robin", "least-queue", "intelligent", "cache-affinity", "mell", "mell-bin-pack");
    private static final List<String> RESEARCH_EXPERIMENTS = List.of(
            "mell_steady_slo", "mell_kv_pressure", "mell_migration_benefit");
    private static final String BASE_URL = "http://localhost:8080";
    private static final double DEFAULT_TTFT_SLO_MS = 2_500.0;
    private static final double DEFAULT_TPOT_SLO_MS = 350.0;
    private static final double DEFAULT_E2E_SLO_MS = 8_000.0;

    @Value("${router.experiment.prompt-file:}")
    private String promptFilePath;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, MutableJob> jobs = new ConcurrentHashMap<>();
    private ExecutorService executor;
    private PromptSource promptSource;

    @PostConstruct
    void init() {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        if (promptFilePath != null && !promptFilePath.isBlank() && Files.exists(Path.of(promptFilePath))) {
            try {
                promptSource = new FilePromptSource(Path.of(promptFilePath));
            } catch (Exception e) {
                log.warn("Failed to load prompt file {}, falling back to synthetic: {}", promptFilePath, e.getMessage());
                promptSource = new SyntheticPromptSource();
            }
        } else {
            promptSource = new SyntheticPromptSource();
        }
    }

    public ExperimentJob start(ExperimentRequest raw) {
        ExperimentRequest req = normalize(raw);
        String id = "exp-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
        int total = req.strategies().size() * req.evictionPolicies().size()
                * req.runsPerConfig() * req.requestsPerRun();
        MutableJob job = new MutableJob(id, req.experiment(), total, metadata(req));
        jobs.put(id, job);
        executor.submit(() -> run(job, req));
        return job.snapshot();
    }

    public ExperimentJob get(String id) {
        MutableJob job = jobs.get(id);
        return job == null ? null : job.snapshot();
    }

    public List<ExperimentJob> history() {
        return jobs.values().stream()
                .map(MutableJob::snapshot)
                .sorted(Comparator.comparingLong(ExperimentJob::startedAtMs).reversed())
                .limit(20)
                .toList();
    }

    public String csv(String id) {
        MutableJob job = jobs.get(id);
        if (job == null) return null;
        StringBuilder sb = new StringBuilder();
        sb.append("experiment_id,experiment,strategy,eviction_policy,run,sequence,prompt_class,prompt_tokens,max_output_tokens,replica_id,status,error,latency_ms,ttft_ms,tpot_ms,queue_wait_ms,output_tokens,cached_tokens,slo_met,kv_utilization,kv_imbalance,cache_hit,kv_evicted,hedged,slot_importance,timestamp_ms\n");
        for (RequestRow r : job.rows) {
            sb.append(String.join(",",
                    esc(r.experimentId()), esc(r.experiment()), esc(r.strategy()), esc(r.evictionPolicy()),
                    String.valueOf(r.run()), String.valueOf(r.sequence()), esc(r.promptClass()),
                    String.valueOf(r.promptTokens()), String.valueOf(r.maxOutputTokens()), esc(r.replicaId()),
                    String.valueOf(r.status()), esc(r.error()), fmt(r.latencyMs()), fmt(r.timeToFirstTokenMs()),
                    fmt(r.tpotMs()), fmt(r.queueWaitMs()), String.valueOf(r.outputTokens()), String.valueOf(r.cachedTokens()),
                    String.valueOf(r.sloMet()), fmt(r.kvUtilization()), fmt(r.kvImbalance()),
                    String.valueOf(r.cacheHit()), String.valueOf(r.kvEvicted()), String.valueOf(r.hedged()),
                    fmt(r.slotImportance()), String.valueOf(r.timestampMs())
            )).append('\n');
        }
        return sb.toString();
    }

    private void run(MutableJob job, ExperimentRequest req) {
        job.status = "running";
        try {
            for (String policy : req.evictionPolicies()) {
                for (String strategy : req.strategies()) {
                    for (int run = 1; run <= req.runsPerConfig(); run++) {
                        if (req.clearCacheBetweenRuns()) clearCache(policy);
                        MigrationStats before = migrationStats();
                        runConfig(job, req, strategy, policy, run);
                        MigrationStats after = migrationStats();
                        job.addMigrationDelta(strategy, policy, before.deltaTo(after));
                    }
                }
            }
            job.summaries = summarize(job.rows, job.migrationDeltas);
            job.status = "completed";
        } catch (Exception e) {
            job.status = "failed: " + e.getMessage();
        } finally {
            job.completedAtMs = System.currentTimeMillis();
        }
    }

    private void runConfig(MutableJob job, ExperimentRequest req, String strategy,
                           String policy, int run) throws Exception {
        AtomicInteger seq = new AtomicInteger();
        List<CompletableFuture<Void>> workers = new ArrayList<>();
        for (int w = 0; w < req.concurrency(); w++) {
            workers.add(CompletableFuture.runAsync(() -> {
                while (true) {
                    int i = seq.getAndIncrement();
                    if (i >= req.requestsPerRun()) return;
                    RequestRow row = send(job.id, req, strategy, policy, run, i + 1);
                    job.rows.add(row);
                    job.completedRequests.incrementAndGet();
                }
            }, executor));
        }
        CompletableFuture.allOf(workers.toArray(new CompletableFuture[0])).get(10, TimeUnit.MINUTES);
    }

    private RequestRow send(String id, ExperimentRequest req, String strategy,
                            String policy, int run, int seq) {
        PromptSource.Prompt prompt = promptSource.next(req.experiment(), seq, req.seed());
        long start = System.nanoTime();
        int status = 0;
        String error = "";
        JsonNode parsed = null;
        try {
            String body = mapper.writeValueAsString(new InferenceRequest(
                    id + "-" + strategy + "-" + run + "-" + seq,
                    prompt.text(), prompt.tokens(), req.maxOutputTokens(), strategy));
            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/v1/generate/stream"))
                    .timeout(Duration.ofSeconds(180))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = http.send(httpReq, HttpResponse.BodyHandlers.ofString());
            status = resp.statusCode();
            if (status == 200) parsed = parseStreamDone(resp.body());
            else error = "HTTP " + status;
            if (status == 200 && parsed == null) {
                error = "incomplete_stream";
            }
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        double latency = (System.nanoTime() - start) / 1_000_000.0;
        int outputTokens = parsed != null ? parsed.path("outputTokens").asInt(0) : 0;
        int cachedTokens = parsed != null ? parsed.path("cachedTokens").asInt(0) : 0;
        double ttftMs = parsed != null ? parsed.path("timeToFirstTokenMs").asDouble(0) : 0.0;
        double tpotMs = outputTokens > 0 ? Math.max(0.0, latency - ttftMs) / outputTokens : 0.0;
        ReplicaSnapshot snapshot = replicaSnapshot();
        String replicaId = parsed != null ? parsed.path("replicaId").asText("") : "";
        double kvUtilization = replicaId.isBlank() ? snapshot.avgKvUtilization() : snapshot.kvUtilization(replicaId);
        boolean complete = status == 200 && error.isBlank() && parsed != null && !replicaId.isBlank() && outputTokens > 0;
        boolean sloMet = complete
                && ttftMs <= req.ttftSloMs()
                && tpotMs <= req.tpotSloMs()
                && latency <= req.e2eSloMs();
        return new RequestRow(id, req.experiment(), strategy, policy, run, seq,
                prompt.kind(), prompt.tokens(), req.maxOutputTokens(),
                replicaId, status, error, latency,
                ttftMs,
                parsed != null ? parsed.path("queueWaitMs").asDouble(0) : 0.0,
                outputTokens,
                cachedTokens,
                tpotMs,
                sloMet,
                kvUtilization,
                snapshot.kvImbalance(),
                parsed != null && parsed.path("cacheHit").asBoolean(false),
                parsed != null && parsed.path("kvEvicted").asBoolean(false),
                false,
                parsed != null ? parsed.path("slotImportance").asDouble(0) : 0.0,
                System.currentTimeMillis());
    }

    private JsonNode parseStreamDone(String body) throws Exception {
        JsonNode last = null;
        for (String line : body.split("\\R")) {
            if (!line.startsWith("data:")) continue;
            JsonNode node = mapper.readTree(line.substring(5).trim());
            if (node.path("done").asBoolean(false)) last = node;
        }
        return last;
    }

    private List<StrategySummary> summarize(List<RequestRow> rows,
                                            Map<String, MigrationDelta> migrationDeltas) {
        Map<String, List<RequestRow>> grouped = rows.stream()
                .collect(Collectors.groupingBy(r -> r.strategy() + "|" + r.evictionPolicy()));
        Map<String, StrategySummary> summaries = new LinkedHashMap<>();
        for (var entry : grouped.entrySet()) {
            List<RequestRow> group = entry.getValue();
            List<RequestRow> ok = group.stream()
                    .filter(r -> r.status() == 200 && r.error().isBlank()
                            && !r.replicaId().isBlank() && r.outputTokens() > 0)
                    .toList();
            double[] lat = ok.stream().mapToDouble(RequestRow::latencyMs).sorted().toArray();
            double[] ttft = ok.stream().mapToDouble(RequestRow::timeToFirstTokenMs).filter(v -> v > 0).sorted().toArray();
            double[] tpot = ok.stream().mapToDouble(RequestRow::tpotMs).filter(v -> v > 0).sorted().toArray();
            double[] kvUtil = ok.stream().mapToDouble(RequestRow::kvUtilization).filter(v -> v >= 0).sorted().toArray();
            double[] kvImbalance = ok.stream().mapToDouble(RequestRow::kvImbalance).filter(v -> v > 0).sorted().toArray();
            Map<String, Integer> reps = ok.stream().filter(r -> !r.replicaId().isBlank())
                    .collect(Collectors.toMap(RequestRow::replicaId, r -> 1, Integer::sum, LinkedHashMap::new));
            double durationSec = Math.max(1.0, (group.stream().mapToLong(RequestRow::timestampMs).max().orElse(0)
                    - group.stream().mapToLong(RequestRow::timestampMs).min().orElse(0)) / 1000.0);
            String[] key = entry.getKey().split("\\|", 2);
            MigrationDelta migration = migrationDeltas.getOrDefault(entry.getKey(), MigrationDelta.ZERO);
            int observedReplicas = reps.size();
            double sloRate = ok.isEmpty() ? 0.0 : ok.stream().filter(RequestRow::sloMet).count() / (double) ok.size();
            int minPodsForSlo = sloRate >= 0.99 && group.size() == ok.size() ? observedReplicas : 0;
            double migrationNetBenefit = migration.estimatedSavedMs() - migration.totalCostMs();
            StrategySummary s = new StrategySummary(key[0], key[1],
                    (int) group.stream().map(RequestRow::run).distinct().count(),
                    group.size(), ok.size(), group.size() - ok.size(),
                    avg(lat), pct(lat, .50), pct(lat, .90), pct(lat, .95), pct(lat, .99),
                    avg(ttft), pct(ttft, .90), pct(ttft, .95),
                    pct(tpot, .95),
                    sloRate,
                    ok.stream().filter(RequestRow::sloMet).count() / durationSec,
                    ok.isEmpty() ? 0 : ok.stream().filter(RequestRow::cacheHit).count() / (double) ok.size(),
                    ok.isEmpty() ? 0 : ok.stream().mapToInt(RequestRow::cachedTokens).average().orElse(0),
                    ok.isEmpty() ? 0 : ok.stream()
                            .mapToDouble(r -> Math.min(1.0, r.cachedTokens() / (double) Math.max(1, r.promptTokens())))
                            .average().orElse(0.0),
                    ok.isEmpty() ? 0 : ok.stream().filter(RequestRow::kvEvicted).count() / (double) ok.size(),
                    ok.size() / durationSec,
                    avg(kvUtil), pct(kvUtil, .95), avg(kvImbalance),
                    pct(lat, .99) / Math.max(1, pct(lat, .50)),
                    entropy(reps, ok.size()), fairness(reps, ok.size()),
                    observedReplicas, minPodsForSlo,
                    migration.attempted(), migration.succeeded(), migration.totalCostMs(),
                    migration.estimatedSavedMs(), migrationNetBenefit,
                    0, 0, ciLow(lat, .95), ciHigh(lat, .95), reps, "");
            summaries.put(entry.getKey(), s);
        }
        StrategySummary baseline = summaries.values().stream()
                .filter(s -> s.strategy().equals("round-robin"))
                .findFirst().orElse(summaries.values().stream().findFirst().orElse(null));
        return summaries.values().stream().map(s -> withInterpretation(s, baseline)).toList();
    }

    private StrategySummary withInterpretation(StrategySummary s, StrategySummary b) {
        double p95Imp = b == null || b.p95LatencyMs() <= 0 ? 0 : (b.p95LatencyMs() - s.p95LatencyMs()) / b.p95LatencyMs() * 100.0;
        double ttftImp = b == null || b.p95TtftMs() <= 0 ? 0 : (b.p95TtftMs() - s.p95TtftMs()) / b.p95TtftMs() * 100.0;
        String interp = "p95 " + signed(p95Imp) + " vs baseline; TTFT p95 " + signed(ttftImp)
                + "; SLO " + Math.round(s.sloAttainmentRate() * 100) + "%"
                + "; useful cache " + Math.round(s.usefulCacheReuseRatio() * 100) + "%"
                + "; fairness " + String.format(Locale.US, "%.2f", s.fairnessScore()) + ".";
        return new StrategySummary(s.strategy(), s.evictionPolicy(), s.runs(), s.requests(), s.successes(), s.errors(),
                s.avgLatencyMs(), s.p50LatencyMs(), s.p90LatencyMs(), s.p95LatencyMs(), s.p99LatencyMs(),
                s.avgTtftMs(), s.p90TtftMs(), s.p95TtftMs(), s.p95TpotMs(),
                s.sloAttainmentRate(), s.sloGoodputRps(), s.cacheHitRate(), s.avgCachedTokens(),
                s.usefulCacheReuseRatio(), s.evictionRate(), s.throughputRps(),
                s.avgKvUtilization(), s.p95KvUtilization(), s.kvImbalance(),
                s.tailAmplification(), s.replicaEntropy(), s.fairnessScore(),
                s.observedReplicas(), s.minPodsForSlo(),
                s.migrationAttempted(), s.migrationSucceeded(), s.migrationTotalCostMs(),
                s.migrationEstimatedSavedMs(), s.migrationNetBenefitMs(),
                p95Imp, ttftImp, s.p95CiLowMs(), s.p95CiHighMs(), s.replicaCounts(), interp);
    }

    private void clearCache(String policy) {
        try {
            String suffix = policy == null || policy.isBlank() ? "" : "?policy=" + policy;
            http.send(HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/v1/admin/replicas/cache/clear" + suffix))
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {}
    }

    private ExperimentRequest normalize(ExperimentRequest r) {
        String exp = r != null && r.experiment() != null ? r.experiment() : "mell_steady_slo";
        if (!RESEARCH_EXPERIMENTS.contains(exp)) exp = "mell_steady_slo";
        List<String> strats = r != null && r.strategies() != null && !r.strategies().isEmpty() ? r.strategies() : DEFAULT_STRATEGIES;
        strats = strats.stream().filter(DEFAULT_STRATEGIES::contains).toList();
        if (strats.isEmpty()) strats = DEFAULT_STRATEGIES;
        List<String> policies = r != null && r.evictionPolicies() != null && !r.evictionPolicies().isEmpty() ? r.evictionPolicies() : List.of("weighted");
        policies = policies.stream().filter(p -> p.equals("weighted") || p.equals("knapsack") || p.equals("lru")).toList();
        if (policies.isEmpty()) policies = List.of("weighted");
        return new ExperimentRequest(exp, strats, policies,
                clamp(r != null ? r.runsPerConfig() : 3, 1, 5),
                clamp(r != null ? r.requestsPerRun() : 80, 20, 240),
                clamp(r != null ? r.concurrency() : 6, 1, 18),
                clamp(r != null ? r.maxOutputTokens() : 16, 8, 32),
                r != null && r.ttftSloMs() > 0 ? r.ttftSloMs() : DEFAULT_TTFT_SLO_MS,
                r != null && r.tpotSloMs() > 0 ? r.tpotSloMs() : DEFAULT_TPOT_SLO_MS,
                r != null && r.e2eSloMs() > 0 ? r.e2eSloMs() : DEFAULT_E2E_SLO_MS,
                clamp(r != null ? r.expectedReplicas() : 6, 2, 6),
                r == null || r.clearCacheBetweenRuns(),
                r != null && r.seed() != 0 ? r.seed() : 590L);
    }

    private Map<String, Object> metadata(ExperimentRequest r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("timestampMs", System.currentTimeMillis());
        m.put("model", "qwen2.5-0.5b-instruct-q4_k_m.gguf");
        m.put("strategies", r.strategies());
        m.put("evictionPolicies", r.evictionPolicies());
        m.put("runsPerConfig", r.runsPerConfig());
        m.put("requestsPerRun", r.requestsPerRun());
        m.put("concurrency", r.concurrency());
        m.put("maxOutputTokens", r.maxOutputTokens());
        m.put("ttftSloMs", r.ttftSloMs());
        m.put("tpotSloMs", r.tpotSloMs());
        m.put("e2eSloMs", r.e2eSloMs());
        m.put("expectedReplicas", r.expectedReplicas());
        m.put("seed", r.seed());
        return m;
    }


    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v <= 0 ? min : v)); }
    private static double avg(double[] xs) { return xs.length == 0 ? 0 : Arrays.stream(xs).average().orElse(0); }
    private static double pct(double[] xs, double p) { return xs.length == 0 ? 0 : xs[Math.max(0, Math.min(xs.length - 1, (int) Math.ceil(xs.length * p) - 1))]; }
    /**
     * Bootstrap confidence interval for a percentile. Resamples the data N times,
     * computes the percentile for each resample, and returns the 2.5th/97.5th
     * percentile of the bootstrap distribution.
     */
    private static double[] bootstrapCi(double[] xs, double p, int nBoot) {
        if (xs.length < 2) { double v = pct(xs, p); return new double[]{v, v}; }
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        double[] bootPcts = new double[nBoot];
        double[] sample = new double[xs.length];
        for (int b = 0; b < nBoot; b++) {
            for (int i = 0; i < xs.length; i++) {
                sample[i] = xs[rng.nextInt(xs.length)];
            }
            Arrays.sort(sample);
            bootPcts[b] = pct(sample, p);
        }
        Arrays.sort(bootPcts);
        return new double[]{bootPcts[(int) (nBoot * 0.025)], bootPcts[(int) (nBoot * 0.975)]};
    }
    private static double ciLow(double[] xs, double p) { return bootstrapCi(xs, p, 1000)[0]; }
    private static double ciHigh(double[] xs, double p) { return bootstrapCi(xs, p, 1000)[1]; }
    private static double std(double[] xs) { double a = avg(xs); return Math.sqrt(Arrays.stream(xs).map(x -> (x-a)*(x-a)).average().orElse(0)); }
    private static String signed(double v) { return (v >= 0 ? "+" : "") + String.format(Locale.US, "%.1f%%", v); }
    private static String fmt(double v) { return String.format(Locale.US, "%.3f", v); }
    private static String esc(String s) { return "\"" + (s == null ? "" : s.replace("\"", "\"\"")) + "\""; }

    private static double entropy(Map<String, Integer> counts, int total) {
        if (total <= 0 || counts.size() <= 1) return 0;
        double h = 0;
        for (int c : counts.values()) {
            double p = c / (double) total;
            h -= p * Math.log(p);
        }
        return h / Math.log(counts.size());
    }

    private static double fairness(Map<String, Integer> counts, int total) {
        if (total <= 0 || counts.isEmpty()) return 0;
        double sum = counts.values().stream().mapToDouble(Integer::doubleValue).sum();
        double sumSq = counts.values().stream().mapToDouble(v -> v * v).sum();
        return sum * sum / (counts.size() * sumSq);
    }

    private ReplicaSnapshot replicaSnapshot() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/v1/replicas"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return ReplicaSnapshot.EMPTY;
            JsonNode replicas = mapper.readTree(resp.body());
            Map<String, Double> kv = new LinkedHashMap<>();
            double sum = 0.0;
            double max = 0.0;
            int count = 0;
            for (JsonNode replica : replicas) {
                if (!replica.path("healthy").asBoolean(false)) continue;
                String id = replica.path("id").asText("");
                if (id.isBlank()) continue;
                double used = replica.path("kvCacheUsedPercent").asDouble(0.0);
                kv.put(id, used);
                sum += used;
                max = Math.max(max, used);
                count++;
            }
            double avg = count > 0 ? sum / count : 0.0;
            double imbalance = avg > 0 ? max / avg : 1.0;
            return new ReplicaSnapshot(kv, avg, imbalance);
        } catch (Exception e) {
            return ReplicaSnapshot.EMPTY;
        }
    }

    private MigrationStats migrationStats() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/v1/admin/replicas/mell/stats"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return MigrationStats.ZERO;
            JsonNode node = mapper.readTree(resp.body());
            return new MigrationStats(
                    node.path("kvMigrationAttempted").asLong(0),
                    node.path("kvMigrationSucceeded").asLong(0),
                    node.path("kvMigrationTotalCostMs").asDouble(0),
                    node.path("estimatedSavedMs").asDouble(0));
        } catch (Exception e) {
            return MigrationStats.ZERO;
        }
    }

    private record ReplicaSnapshot(Map<String, Double> kvUtilization,
                                   double avgKvUtilization,
                                   double kvImbalance) {
        static final ReplicaSnapshot EMPTY = new ReplicaSnapshot(Map.of(), 0.0, 1.0);

        double kvUtilization(String replicaId) {
            return kvUtilization.getOrDefault(replicaId, avgKvUtilization);
        }
    }

    private record MigrationStats(long attempted, long succeeded,
                                  double totalCostMs, double estimatedSavedMs) {
        static final MigrationStats ZERO = new MigrationStats(0, 0, 0.0, 0.0);

        MigrationDelta deltaTo(MigrationStats after) {
            return new MigrationDelta(
                    Math.max(0, after.attempted - attempted),
                    Math.max(0, after.succeeded - succeeded),
                    Math.max(0.0, after.totalCostMs - totalCostMs),
                    Math.max(0.0, after.estimatedSavedMs - estimatedSavedMs));
        }
    }

    private record MigrationDelta(long attempted, long succeeded,
                                  double totalCostMs, double estimatedSavedMs) {
        static final MigrationDelta ZERO = new MigrationDelta(0, 0, 0.0, 0.0);

        MigrationDelta plus(MigrationDelta other) {
            return new MigrationDelta(attempted + other.attempted,
                    succeeded + other.succeeded,
                    totalCostMs + other.totalCostMs,
                    estimatedSavedMs + other.estimatedSavedMs);
        }
    }

    private static final class MutableJob {
        final String id;
        final String experiment;
        final long startedAtMs = System.currentTimeMillis();
        volatile long completedAtMs;
        volatile String status = "queued";
        final int totalRequests;
        final AtomicInteger completedRequests = new AtomicInteger();
        final Map<String, Object> metadata;
        final List<RequestRow> rows = new CopyOnWriteArrayList<>();
        final ConcurrentHashMap<String, MigrationDelta> migrationDeltas = new ConcurrentHashMap<>();
        volatile List<StrategySummary> summaries = List.of();

        MutableJob(String id, String experiment, int totalRequests, Map<String, Object> metadata) {
            this.id = id; this.experiment = experiment; this.totalRequests = totalRequests; this.metadata = metadata;
        }

        void addMigrationDelta(String strategy, String policy, MigrationDelta delta) {
            migrationDeltas.merge(strategy + "|" + policy, delta, MigrationDelta::plus);
        }

        ExperimentJob snapshot() {
            return new ExperimentJob(id, status, experiment, startedAtMs, completedAtMs,
                    completedRequests.get(), totalRequests, metadata, List.copyOf(rows), summaries);
        }
    }
}
