package com.example.router.kafka;

import com.example.router.model.InferenceResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/**
 * In-memory registry of async inference jobs submitted via the Kafka path.
 *
 * Lifecycle:
 *   1. RouterController calls {@link #create(String)} before publishing to Kafka.
 *      The returned future is what the long-poll endpoint blocks on.
 *   2. KafkaResponseListener calls {@link #complete(String, InferenceResponse)}
 *      when the replica publishes a response on llm-responses.
 *   3. RouterController's GET /v1/jobs/{id} calls {@link #get(String)} and
 *      blocks the virtual thread until the future resolves or times out.
 *   4. Completed jobs are evicted after 5 minutes by the scheduler.
 *
 * This replaces the old ConcurrentHashMap inside KafkaRoutingGateway — moving
 * job ownership to a dedicated bean so the router controller can access futures
 * independently of the Kafka gateway.
 */
@Component
public class JobStore {

    private static final Logger log = LoggerFactory.getLogger(JobStore.class);
    private static final long TTL_MS = 5 * 60 * 1_000L;   // 5 minutes

    private final ConcurrentHashMap<String, PendingJob> jobs = new ConcurrentHashMap<>();

    /**
     * Register a new job and return its CompletableFuture.
     * Must be called before publishing the request to Kafka so the future exists
     * when the response arrives (no lost-race).
     */
    public CompletableFuture<InferenceResponse> create(String jobId) {
        CompletableFuture<InferenceResponse> future = new CompletableFuture<>();
        jobs.put(jobId, new PendingJob(future, System.currentTimeMillis()));
        return future;
    }

    /**
     * Returns the future for this job, or {@code null} if the job is unknown
     * (never submitted, or already evicted after TTL).
     */
    public CompletableFuture<InferenceResponse> get(String jobId) {
        PendingJob job = jobs.get(jobId);
        return job != null ? job.future() : null;
    }

    /**
     * Resolve the job's future with the given response.
     * Called by KafkaResponseListener on the llm-responses topic.
     * The entry stays in the map until TTL eviction so a late poll can still
     * retrieve the result.
     */
    public void complete(String jobId, InferenceResponse response) {
        PendingJob job = jobs.get(jobId);
        if (job != null) {
            job.future().complete(response);
            log.debug("Job completed: jobId={}", jobId);
        } else {
            log.warn("Received response for unknown jobId={}; " +
                     "possible late delivery after TTL eviction", jobId);
        }
    }

    /** Number of jobs whose futures have not yet resolved. */
    public int pendingCount() {
        return (int) jobs.values().stream()
                .filter(j -> !j.future().isDone())
                .count();
    }

    /** Total jobs tracked (including completed-but-not-yet-evicted). */
    public int totalTracked() { return jobs.size(); }

    // Evict stale jobs every 60 s.  Futures still pending after TTL are failed
    // so virtual threads blocking on them don't hang indefinitely.
    @Scheduled(fixedDelay = 60_000)
    public void evictExpired() {
        long cutoff = System.currentTimeMillis() - TTL_MS;
        int[] evicted = {0};
        jobs.entrySet().removeIf(e -> {
            if (e.getValue().createdMs() < cutoff) {
                e.getValue().future().completeExceptionally(
                        new TimeoutException("Job " + e.getKey() + " expired after 5 minutes"));
                evicted[0]++;
                return true;
            }
            return false;
        });
        if (evicted[0] > 0) {
            log.warn("Evicted {} expired jobs from JobStore", evicted[0]);
        }
    }

    private record PendingJob(
            CompletableFuture<InferenceResponse> future,
            long createdMs
    ) {}
}
