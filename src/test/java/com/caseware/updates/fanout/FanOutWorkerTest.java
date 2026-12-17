package com.caseware.updates.fanout;

import static com.caseware.updates.fanout.TestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.caseware.updates.fanout.Downstream.EngagementTemplateState;
import com.caseware.updates.fanout.FanOutWorker.Outcome;
import com.caseware.updates.fanout.ProjectionSink.InMemoryProjection;
import com.caseware.updates.fanout.TestSupport.FakeClock;
import com.caseware.updates.fanout.TestSupport.FakeDownstream;
import com.caseware.updates.fanout.TestSupport.FakeDownstream.Step;
import com.caseware.updates.fanout.TestSupport.SimulatedCrash;
import com.caseware.updates.fanout.WorkModel.CompletionResult;
import com.caseware.updates.fanout.WorkModel.EnqueueResult;
import com.caseware.updates.fanout.WorkModel.Lease;
import com.caseware.updates.fanout.WorkModel.Priority;
import com.caseware.updates.fanout.WorkModel.Status;
import com.caseware.updates.fanout.WorkModel.WorkItem;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import com.caseware.updates.fanout.WorkModel.WorkerConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests of the worker against the in-memory store. Time is a fake clock; nothing waits
 * for the real 60-second downstream call. Work runs inline (direct executor) unless a test needs
 * real parallelism.
 */
class FanOutWorkerTest {

    private static final Duration LEASE = Duration.ofMinutes(3);
    private static final WorkKey E1 = new WorkKey("firm-a", "eng-1");

    private FakeClock clock;
    private InMemoryWorkStore store;
    private FakeDownstream downstream;
    private InMemoryProjection projection;

    @BeforeEach
    void setUp() {
        clock = new FakeClock(T0);
        store = new InMemoryWorkStore(10);
        downstream = new FakeDownstream();
        projection = new InMemoryProjection();
    }

    private FanOutWorker worker(String id) {
        return worker(id, store, 4, Runnable::run);
    }

    private FanOutWorker worker(String id, WorkStore s, int maxInFlight, java.util.concurrent.Executor ex) {
        WorkerConfig cfg = new WorkerConfig(id, maxInFlight, Duration.ofSeconds(90), LEASE,
                Duration.ofSeconds(30), 4);
        // random = 1.0 makes the jittered delay its (deterministic) upper bound
        BackoffPolicy backoff = new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 1.0);
        return new FanOutWorker(cfg, s, downstream, projection, backoff, clock, ex);
    }

    private void enqueue(WorkKey key, long generation) {
        store.enqueue(new WorkRequest(key, generation, Priority.PUBLISH_REPAIR, 0), clock.instant());
    }

    private WorkItem item(WorkKey key) {
        return store.get(key).orElseThrow();
    }

    @Test
    @DisplayName("normal processing: one downstream call, projection updated, item completed")
    void normalProcessing() {
        enqueue(E1, 1);
        assertEquals(1, worker("w1").pollOnce());

        assertEquals(Status.COMPLETED, item(E1).status());
        assertEquals(1, item(E1).completedGeneration());
        assertEquals(1, downstream.calls.get());
        assertEquals("v4", projection.get(E1).orElseThrow().appliedVersionId());
    }

    @Test
    @DisplayName("duplicate delivery of the same publish event coalesces onto one item and one call")
    void duplicateDelivery() {
        enqueue(E1, 7);
        assertEquals(EnqueueResult.IGNORED_DUPLICATE_OR_STALE,
                store.enqueue(new WorkRequest(E1, 7, Priority.PUBLISH_REPAIR, 0), clock.instant()));
        worker("w1").pollOnce();
        // redelivered again after completion: still ignored, no second downstream call
        enqueue(E1, 7);
        worker("w1").pollOnce();

        assertEquals(1, downstream.calls.get());
        assertEquals(Status.COMPLETED, item(E1).status());
    }

    @Test
    @DisplayName("two workers racing: only one obtains the lease")
    void twoWorkersRacing() {
        enqueue(E1, 1);
        var a = store.tryClaim("worker-a", clock.instant(), LEASE, 4);
        var b = store.tryClaim("worker-b", clock.instant(), LEASE, 4);

        assertTrue(a.isPresent());
        assertTrue(b.isEmpty());
        assertEquals(0, worker("worker-b").pollOnce());
        assertEquals("worker-a", item(E1).leaseOwner());
    }

    @Test
    @DisplayName("transient failure is retried with backoff, then succeeds")
    void transientThenSuccess() {
        enqueue(E1, 1);
        downstream.script(E1, Step.TRANSIENT);
        FanOutWorker w = worker("w1");

        w.pollOnce();
        WorkItem afterFailure = item(E1);
        assertEquals(Status.PENDING, afterFailure.status());
        assertEquals(T0.plusSeconds(30), afterFailure.nextAttemptAt()); // attempt 1 => base delay
        assertTrue(afterFailure.lastError().startsWith("TRANSIENT"));

        clock.advance(Duration.ofSeconds(29));
        assertEquals(0, w.pollOnce(), "not due yet");

        clock.advance(Duration.ofSeconds(1));
        assertEquals(1, w.pollOnce());
        assertEquals(Status.COMPLETED, item(E1).status());
        assertEquals(2, downstream.calls.get());
    }

    @Test
    @DisplayName("throttling honours Retry-After as a floor on the backoff")
    void throttlingHonoursRetryAfter() {
        enqueue(E1, 1);
        downstream.script(E1, Step.THROTTLED);
        worker("w1").pollOnce();
        assertEquals(T0.plus(Duration.ofMinutes(2)), item(E1).nextAttemptAt());
    }

    @Test
    @DisplayName("permanent failure dead-letters immediately; operator replay re-runs it")
    void permanentFailureAndReplay() {
        enqueue(E1, 1);
        downstream.script(E1, Step.PERMANENT);
        FanOutWorker w = worker("w1");

        w.pollOnce();
        assertEquals(Status.DEAD, item(E1).status());
        assertTrue(item(E1).lastError().startsWith("PERMANENT"));
        assertEquals(List.of(item(E1)), store.listByStatus(Status.DEAD, 10));
        assertEquals(1, downstream.calls.get(), "permanent failures are not retried");

        assertTrue(store.replay(E1, clock.instant()));
        w.pollOnce();
        assertEquals(Status.COMPLETED, item(E1).status());
    }

    @Test
    @DisplayName("transient failures exhaust the bounded attempt budget and dead-letter")
    void retriesExhausted() {
        enqueue(E1, 1);
        downstream.script(E1, Step.TRANSIENT, Step.TRANSIENT, Step.TRANSIENT, Step.TRANSIENT);
        FanOutWorker w = worker("w1");
        for (int i = 0; i < 4; i++) {
            w.pollOnce();
            clock.advance(Duration.ofMinutes(31)); // beyond the backoff cap
        }
        assertEquals(Status.DEAD, item(E1).status());
        assertTrue(item(E1).lastError().startsWith("RETRIES_EXHAUSTED after 4"));
        assertEquals(4, downstream.calls.get());
    }

    @Test
    @DisplayName("expired lease is acquired by a replacement worker with a higher fencing token")
    void leaseExpiryAndReplacement() {
        enqueue(E1, 1);
        Lease hung = store.tryClaim("worker-a", clock.instant(), LEASE, 4).orElseThrow();

        clock.advance(LEASE.minusSeconds(1));
        assertEquals(0, worker("worker-b").pollOnce(), "lease still valid");

        clock.advance(Duration.ofSeconds(1));
        assertEquals(1, worker("worker-b").pollOnce());
        assertEquals(Status.COMPLETED, item(E1).status());
        assertTrue(item(E1).fencingToken() > hung.fencingToken());
    }

    @Test
    @DisplayName("crash before the downstream call completes: replacement does the work once")
    void crashBeforeDownstreamCompletion() {
        enqueue(E1, 1);
        downstream.script(E1, Step.CRASH_BEFORE_EFFECT);

        assertThrows(SimulatedCrash.class, () -> worker("worker-a").pollOnce());
        assertEquals(Status.LEASED, item(E1).status(), "nothing recorded; lease left to expire");

        clock.advance(LEASE);
        worker("worker-b").pollOnce();
        assertEquals(Status.COMPLETED, item(E1).status());
        assertEquals(1, downstream.executions.get());
    }

    @Test
    @DisplayName("crash after downstream success but before acknowledgement: no duplicate effect")
    void crashAfterDownstreamSuccessBeforeAck() {
        enqueue(E1, 1);
        downstream.script(E1, Step.CRASH_AFTER_EFFECT);

        assertThrows(SimulatedCrash.class, () -> worker("worker-a").pollOnce());
        assertEquals(Status.LEASED, item(E1).status());
        assertEquals(1, downstream.executions.get(), "the downstream DID do the work");

        clock.advance(LEASE);
        worker("worker-b").pollOnce();

        assertEquals(Status.COMPLETED, item(E1).status());
        assertEquals(2, downstream.calls.get(), "at-least-once delivery: the call was repeated");
        assertEquals(1, downstream.executions.get(), "idempotency key prevented a second rehydration");
        assertEquals(1, downstream.executionsByIdempotencyKey.get("verify-baseline:firm-a:eng-1:gen-1"));
        assertEquals("v4", projection.get(E1).orElseThrow().appliedVersionId());
    }

    @Test
    @DisplayName("a stale worker cannot complete, retry or dead-letter a lease it no longer owns")
    void staleWorkerCannotComplete() {
        enqueue(E1, 1);
        Lease stale = store.tryClaim("worker-a", clock.instant(), LEASE, 4).orElseThrow();
        clock.advance(LEASE);
        Lease fresh = store.tryClaim("worker-b", clock.instant(), LEASE, 4).orElseThrow();

        assertEquals(CompletionResult.LEASE_LOST, store.complete(stale, clock.instant()));
        assertFalse(store.retryLater(stale, clock.instant(), "late"));
        assertFalse(store.deadLetter(stale, "late"));
        assertEquals(Outcome.LEASE_LOST, worker("worker-a").process(stale));
        assertEquals(Status.LEASED, item(E1).status(), "worker-b still owns it");

        assertEquals(CompletionResult.COMPLETED, store.complete(fresh, clock.instant()));
    }

    @Test
    @DisplayName("an older publish event never regresses the requested generation")
    void stalePublicationDoesNotOverwriteNewerTarget() {
        enqueue(E1, 7);
        assertEquals(EnqueueResult.IGNORED_DUPLICATE_OR_STALE,
                store.enqueue(new WorkRequest(E1, 5, Priority.PUBLISH_REPAIR, 0), clock.instant()));
        assertEquals(7, item(E1).requestedGeneration());

        worker("w1").pollOnce();
        assertEquals(7, item(E1).completedGeneration());
    }

    @Test
    @DisplayName("a newer publish arriving mid-flight re-queues the item under a new idempotency key")
    void newerGenerationDuringProcessing() {
        enqueue(E1, 5);
        Lease lease = store.tryClaim("w1", clock.instant(), LEASE, 4).orElseThrow();
        assertEquals(EnqueueResult.GENERATION_ADVANCED,
                store.enqueue(new WorkRequest(E1, 7, Priority.PUBLISH_REPAIR, 0), clock.instant()));

        assertEquals(Outcome.REQUEUED, worker("w1").process(lease));
        assertEquals(5, item(E1).completedGeneration());
        assertEquals(Status.PENDING, item(E1).status());

        worker("w1").pollOnce();
        assertEquals(7, item(E1).completedGeneration());
        assertEquals(2, downstream.executions.get(), "gen-5 and gen-7 are distinct logical work");
    }

    @Test
    @DisplayName("an observation older than an event already in the projection does not overwrite it")
    void staleObservationDoesNotOverwriteNewerProjection() {
        // User accepted v7 while the 60 s load was in flight: projector already applied revision 3.
        projection.applyEvent(new EngagementTemplateState(E1, "AUDIT-CA", "CA", "v7", "sha256:v7", 3, T0));
        downstream.reportRevision(E1, 2); // the load read the engagement before the decision
        enqueue(E1, 1);

        worker("w1").pollOnce();

        assertEquals("v7", projection.get(E1).orElseThrow().appliedVersionId());
        assertEquals(Status.COMPLETED, item(E1).status());
    }

    @Test
    @DisplayName("an item whose worker dies on every attempt is dead-lettered, not looped forever")
    void poisonItemIsDeadLettered() {
        enqueue(E1, 1);
        for (int i = 0; i < 4; i++) {
            downstream.script(E1, Step.CRASH_BEFORE_EFFECT);
            assertThrows(SimulatedCrash.class, () -> worker("w").pollOnce());
            clock.advance(LEASE);
        }
        assertEquals(0, worker("w").pollOnce());
        assertEquals(Status.DEAD, item(E1).status());
        assertTrue(item(E1).lastError().startsWith("LEASE_EXPIRED on final attempt 4"));
    }

    @Test
    @DisplayName("the global downstream limit holds across many workers running in parallel")
    void concurrencyLimitNeverExceeded() throws Exception {
        int permits = 3;
        InMemoryWorkStore shared = new InMemoryWorkStore(permits);
        for (int i = 0; i < 40; i++) {
            shared.enqueue(new WorkRequest(new WorkKey("firm-" + (i % 5), "eng-" + i), 1,
                    Priority.BACKFILL, i / 5), clock.instant());
        }
        downstream.simulateWork(Duration.ofMillis(15));
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<FanOutWorker> workers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            workers.add(worker("worker-" + w, shared, 4, pool)); // 16 local slots in total > 3 permits
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (shared.listByStatus(Status.COMPLETED, 100).size() < 40 && System.nanoTime() < deadline) {
            workers.forEach(FanOutWorker::pollOnce);
            Thread.sleep(2);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(40, shared.listByStatus(Status.COMPLETED, 100).size());
        assertTrue(downstream.peakInFlight.get() <= permits,
                "peak " + downstream.peakInFlight.get() + " exceeded " + permits);
        assertTrue(downstream.peakInFlight.get() >= 2, "test should actually exercise parallelism");
        assertEquals(40, downstream.executions.get(), "each engagement loaded exactly once");
    }

    @Test
    @DisplayName("worker config rejects a lease that could expire while a call is still running")
    void leaseMustOutliveCall() {
        assertThrows(IllegalArgumentException.class, () -> new WorkerConfig("w", 1,
                Duration.ofSeconds(90), Duration.ofSeconds(100), Duration.ofSeconds(30), 3));
    }

    @Test
    @DisplayName("backoff is bounded by the cap and grows exponentially")
    void backoffBounded() {
        BackoffPolicy p = new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 0.999);
        assertTrue(p.delayAfter(1, java.util.Optional.empty()).compareTo(Duration.ofSeconds(30)) < 0);
        assertTrue(p.delayAfter(3, java.util.Optional.empty()).compareTo(Duration.ofSeconds(100)) > 0);
        assertTrue(p.delayAfter(50, java.util.Optional.empty()).compareTo(Duration.ofMinutes(30)) <= 0);
        BackoffPolicy zero = new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 0.0);
        assertEquals(Duration.ofMinutes(2), zero.delayAfter(1, java.util.Optional.of(Duration.ofMinutes(2))));
    }
}
