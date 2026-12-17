package com.caseware.updates.fanout;

import static com.caseware.updates.fanout.TestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.caseware.updates.fanout.Downstream.EngagementTemplateState;
import com.caseware.updates.fanout.FanOutWorker.Outcome;
import com.caseware.updates.fanout.ProjectionSink.InMemoryProjection;
import com.caseware.updates.fanout.ProjectionSink.InMemoryProjection.Trust;
import com.caseware.updates.fanout.TestSupport.DeferredExecutor;
import com.caseware.updates.fanout.TestSupport.FakeClock;
import com.caseware.updates.fanout.TestSupport.FakeDownstream;
import com.caseware.updates.fanout.WorkModel.Priority;
import com.caseware.updates.fanout.WorkModel.Status;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import com.caseware.updates.fanout.WorkModel.WorkerConfig;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * What the permit count does and does not bound. Durable permit ownership is always <= C. Actual
 * downstream operations are <= C only with the start-deadline check, the downstream deadline
 * contract, and a permit quarantine of at least the downstream's maximum runtime.
 */
class CapacityAndDeadlineTest {

    private static final Duration LEASE = Duration.ofMinutes(3);
    private static final WorkKey E1 = new WorkKey("firm-a", "eng-1");

    private FakeClock clock;
    private FakeDownstream downstream;
    private InMemoryProjection projection;

    @BeforeEach
    void setUp() {
        clock = new FakeClock(T0);
        downstream = new FakeDownstream();
        projection = new InMemoryProjection();
    }

    private FanOutWorker worker(String id, WorkStore store, Executor ex, FanOutWorker.VerificationCheck check) {
        return new FanOutWorker(
                new WorkerConfig(id, 2, Duration.ofSeconds(90), LEASE, Duration.ofSeconds(30), 4),
                store, downstream, projection,
                new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 1.0),
                clock, ex, check);
    }

    private FanOutWorker worker(String id, WorkStore store) {
        return worker(id, store, Runnable::run, FanOutWorker.VerificationCheck.NEVER);
    }

    @Test
    @DisplayName("stalled between claim and call: the worker does not start a call it cannot finish in its lease")
    void stalledBeforeCallDoesNotStartDownstream() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        DeferredExecutor stalled = new DeferredExecutor();
        assertEquals(1, worker("w1", store, stalled, FanOutWorker.VerificationCheck.NEVER).pollOnce());

        clock.advance(Duration.ofSeconds(61)); // 61 + 90 s timeout > 180 - 30 s budget
        stalled.runAll();

        assertEquals(0, downstream.calls.get(), "no call started past the lease budget");
        assertEquals(Status.PENDING, store.get(E1).orElseThrow().status(), "released for another attempt");
        assertTrue(store.get(E1).orElseThrow().lastError().startsWith("NOT_STARTED"));
    }

    @Test
    @DisplayName("each request carries an absolute deadline inside the lease, for the downstream to enforce")
    void requestCarriesDeadline() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        AtomicReference<Downstream.Request> seen = new AtomicReference<>();
        Downstream recording = request -> {
            seen.set(request);
            return downstream.readTemplateState(request);
        };
        new FanOutWorker(new WorkerConfig("w", 1, Duration.ofSeconds(90), LEASE, Duration.ofSeconds(30), 4),
                store, recording, projection,
                new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 1.0),
                clock, Runnable::run).pollOnce();
        assertEquals(T0.plus(LEASE).minusSeconds(30), seen.get().deadline());
        assertFalse(T0.plus(seen.get().timeout()).isAfter(seen.get().deadline()));
    }

    @Test
    @DisplayName("without quarantine, a call stalled past its lease CAN overlap its replacement (documented limit)")
    void withoutQuarantineStalledCallCanOverlap() {
        InMemoryWorkStore store = new InMemoryWorkStore(1, Duration.ZERO);
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        AtomicReference<Integer> replacementDispatched = new AtomicReference<>();
        downstream.duringNextExecution(() -> {
            clock.advance(Duration.ofMinutes(4)); // pathological stall: server still working
            replacementDispatched.set(worker("w2", store).pollOnce());
        });

        Outcome first = worker("w1", store).process(
                store.tryClaim("w1", T0, LEASE, 4).orElseThrow());

        assertEquals(1, replacementDispatched.get());
        assertEquals(2, downstream.peakInFlight.get(), "durable permits held at 1, real operations reached 2");
        assertEquals(Outcome.LEASE_LOST, first, "but the stale worker's writes are fenced");
    }

    @Test
    @DisplayName("with quarantine >= downstream max runtime, the replacement waits: no overlap")
    void permitQuarantinePreventsOverlapWithStalledCall() {
        InMemoryWorkStore store = new InMemoryWorkStore(1, Duration.ofMinutes(5));
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        AtomicReference<Integer> replacementDispatched = new AtomicReference<>();
        downstream.duringNextExecution(() -> {
            clock.advance(Duration.ofMinutes(4));
            replacementDispatched.set(worker("w2", store).pollOnce());
        });

        Outcome first = worker("w1", store).process(store.tryClaim("w1", T0, LEASE, 4).orElseThrow());

        assertEquals(0, replacementDispatched.get(), "permit still quarantined at +4 min");
        assertEquals(1, downstream.peakInFlight.get());
        assertEquals(Outcome.COMPLETED, first, "late but unique: nobody took over, so completion is valid");
    }

    @Test
    @DisplayName("a crashed worker's permit is reusable only after lease + quarantine")
    void crashedPermitReleasedAfterQuarantine() {
        InMemoryWorkStore store = new InMemoryWorkStore(1, Duration.ofMinutes(5));
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        store.tryClaim("dead-pod", T0, LEASE, 4).orElseThrow(); // then the pod dies

        clock.advance(LEASE);
        assertEquals(0, worker("w2", store).pollOnce(), "item claimable, permit quarantined");
        clock.advance(Duration.ofMinutes(5));
        assertEquals(1, worker("w2", store).pollOnce());
        assertEquals(Status.COMPLETED, store.get(E1).orElseThrow().status());
    }

    @Test
    @DisplayName("already verified (e.g. by an organic open) before the claim: completed without a downstream call")
    void skipsWorkAlreadyVerified() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        projection.seedUnverified(E1, "AUDIT", 0);
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        // The user opens the file: engagement management emits Loaded with the applied version.
        projection.applyEvent(new EngagementTemplateState(E1, "AUDIT", "CA", "v4", "sha256:v4", 1, T0));

        AtomicInteger dispatched = new AtomicInteger(worker("w", store, Runnable::run, projection).pollOnce());

        assertEquals(1, dispatched.get());
        assertEquals(0, downstream.calls.get());
        assertEquals(Status.COMPLETED, store.get(E1).orElseThrow().status());
    }

    @Test
    @DisplayName("an observation made for an older epoch cannot restore trust in a suspect baseline")
    void oldEpochObservationDoesNotClearSuspicion() {
        projection.applyEvent(new EngagementTemplateState(E1, "AUDIT", "CA", "v4", "sha256:v4", 3, T0));
        long epoch = projection.markSuspect(E1);
        EngagementTemplateState sameRevision =
                new EngagementTemplateState(E1, "AUDIT", "CA", "v4", "sha256:v4", 3, T0);

        projection.applyVerified(sameRevision, epoch - 1);
        assertEquals(Trust.SUSPECT, projection.row(E1).orElseThrow().trust());
        assertFalse(projection.isVerified(E1, epoch));

        projection.applyVerified(sameRevision, epoch);
        assertEquals(Trust.TRUSTED, projection.row(E1).orElseThrow().trust());
        assertTrue(projection.isVerified(E1, epoch));
    }

    private FanOutWorker workerWithAttempts(String id, WorkStore store, int maxAttempts) {
        return new FanOutWorker(
                new WorkerConfig(id, 1, Duration.ofSeconds(90), LEASE, Duration.ofSeconds(30), maxAttempts),
                store, downstream, projection,
                new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 1.0),
                clock, Runnable::run);
    }

    private static final WorkKey E2 = new WorkKey("firm-b", "eng-2");

    @Test
    @DisplayName("client timeout (outcome unknown): permit held until the request deadline, then reclaimed")
    void clientTimeoutHoldsPermitUntilDeadline() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        store.enqueue(new WorkRequest(E2, 0, Priority.BACKFILL, 1), T0);
        downstream.script(E1, FakeDownstream.Step.TIMEOUT);

        assertEquals(1, workerWithAttempts("a", store, 4).pollOnce()); // E1 times out at the client
        var e1 = store.get(E1).orElseThrow();
        java.time.Instant deadline = T0.plus(LEASE).minusSeconds(30);
        assertEquals(Status.PENDING, e1.status());
        assertEquals(deadline, e1.nextAttemptAt(), "no second operation for E1 while the first may run");

        clock.advance(Duration.ofSeconds(1));
        assertEquals(0, workerWithAttempts("b", store, 4).pollOnce(), "E2 cannot take E1's possibly-busy capacity");

        clock.advance(Duration.between(T0.plusSeconds(1), deadline));
        assertTrue(workerWithAttempts("b", store, 4).pollOnce() >= 1, "safe reclamation at the deadline");
        assertEquals(Status.COMPLETED, store.get(E2).orElseThrow().status());
    }

    @Test
    @DisplayName("confirmed termination (downstream answered 503): permit released immediately")
    void confirmedTerminationReleasesImmediately() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        store.enqueue(new WorkRequest(E2, 0, Priority.BACKFILL, 1), T0);
        downstream.script(E1, FakeDownstream.Step.TRANSIENT);

        assertEquals(2, workerWithAttempts("a", store, 4).pollOnce(), "permit freed at once, E2 claimed in the same poll");
        assertEquals(Status.PENDING, store.get(E1).orElseThrow().status());
        assertEquals(T0.plusSeconds(30), store.get(E1).orElseThrow().nextAttemptAt(), "normal backoff, no hold");
        assertEquals(Status.COMPLETED, store.get(E2).orElseThrow().status());
    }

    @Test
    @DisplayName("timeout on the final attempt: dead-lettered, but the permit is still held to the deadline")
    void uncertainFinalAttemptKeepsPermit() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        store.enqueue(new WorkRequest(E1, 0, Priority.BACKFILL, 0), T0);
        store.enqueue(new WorkRequest(E2, 0, Priority.BACKFILL, 1), T0);
        downstream.script(E1, FakeDownstream.Step.TIMEOUT);

        workerWithAttempts("a", store, 1).pollOnce();
        assertEquals(Status.DEAD, store.get(E1).orElseThrow().status());
        assertEquals(0, workerWithAttempts("b", store, 1).pollOnce());
        clock.advance(LEASE.minusSeconds(30));
        assertEquals(1, workerWithAttempts("b", store, 1).pollOnce());
    }

    @Test
    @DisplayName("H03: same revision, conflicting state: a conflict, never a confirmation")
    void sameRevisionConflictIsNotTrusted() {
        projection.applyEvent(new EngagementTemplateState(E1, "AUDIT", "CA", "v5", "sha256:v5", 10, T0));
        long epoch = projection.markSuspect(E1);

        assertEquals(ProjectionSink.ApplyResult.CONFLICT, projection.applyVerified(
                new EngagementTemplateState(E1, "AUDIT", "CA", "v4", "sha256:v4", 10, T0), epoch));
        assertFalse(projection.isVerified(E1, epoch));
        assertEquals(Trust.SUSPECT, projection.row(E1).orElseThrow().trust());
        assertEquals("v5", projection.get(E1).orElseThrow().appliedVersionId());

        assertEquals(ProjectionSink.ApplyResult.APPLIED, projection.applyVerified(
                new EngagementTemplateState(E1, "AUDIT", "CA", "v5", "sha256:v5", 10, T0), epoch),
                "an identical state at the same revision is a genuine confirmation");
    }

    @Test
    @DisplayName("H03: the worker routes a same-revision conflict to the dead-letter queue for an operator")
    void conflictIsDeadLettered() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        projection.applyEvent(new EngagementTemplateState(E1, "AUDIT", "CA", "v5", "sha256:v5", 1, T0));
        long epoch = projection.markSuspect(E1);
        store.enqueue(new WorkRequest(E1, epoch, Priority.PUBLISH_REPAIR, 0), T0);
        // The fake downstream reports v4 at revision 1: same revision, different version.
        worker("w", store, Runnable::run, projection).pollOnce();

        var item = store.get(E1).orElseThrow();
        assertEquals(Status.DEAD, item.status());
        assertTrue(item.lastError().startsWith("UNRESOLVED_BASELINE"));
    }

    @Test
    @DisplayName("CONFLICT is handled explicitly even if an event restored trust while the call was in flight")
    void conflictAfterConcurrentTrustRestoreIsDeadLettered() {
        InMemoryWorkStore store = new InMemoryWorkStore(1);
        projection.applyEvent(new EngagementTemplateState(E1, "AUDIT", "CA", "v5", "sha256:v5", 1, T0));
        long epoch = projection.markSuspect(E1);
        store.enqueue(new WorkRequest(E1, epoch, Priority.PUBLISH_REPAIR, 0), T0);
        downstream.reportRevision(E1, 2); // the load will report v4 at revision 2
        downstream.duringNextExecution(() ->  // meanwhile an authoritative event restores trust at revision 2
                projection.applyEvent(new EngagementTemplateState(E1, "AUDIT", "CA", "v5", "sha256:v5", 2, T0)));

        worker("w", store, Runnable::run, projection).pollOnce();

        assertTrue(projection.isVerified(E1, epoch), "the event made the row trusted, so isVerified alone cannot catch it");
        var item = store.get(E1).orElseThrow();
        assertEquals(Status.DEAD, item.status(), "a confirmed same-revision contradiction is never completed");
        assertTrue(item.lastError().startsWith("UNRESOLVED_BASELINE: conflict"));
    }
}
