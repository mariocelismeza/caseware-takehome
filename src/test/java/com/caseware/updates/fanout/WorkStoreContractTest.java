package com.caseware.updates.fanout;

import static com.caseware.updates.fanout.TestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.caseware.updates.fanout.WorkModel.CompletionResult;
import com.caseware.updates.fanout.WorkModel.EnqueueResult;
import com.caseware.updates.fanout.WorkModel.Lease;
import com.caseware.updates.fanout.WorkModel.Priority;
import com.caseware.updates.fanout.WorkModel.Status;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The store contract every adapter must satisfy. Run against the in-memory fake and against a real
 * SQL database (H2) through separate connections, so the guarantees do not depend on JVM locking.
 */
abstract class WorkStoreContractTest {

    static final Duration LEASE = Duration.ofMinutes(3);
    static final WorkKey E1 = new WorkKey("firm-a", "eng-1");

    abstract WorkStore newStore(int permits, Duration permitQuarantine);

    WorkStore newStore(int permits) {
        return newStore(permits, Duration.ZERO);
    }

    /** A second store instance over the same storage, i.e. another worker process. */
    abstract WorkStore anotherInstance(WorkStore store);

    static WorkRequest req(WorkKey key, long gen, Priority p, long rank) {
        return new WorkRequest(key, gen, p, rank);
    }

    @Test
    @DisplayName("enqueue is idempotent per generation and monotonic across generations")
    void enqueueSemantics() {
        WorkStore s = newStore(2);
        assertEquals(EnqueueResult.CREATED, s.enqueue(req(E1, 3, Priority.BACKFILL, 0), T0));
        assertEquals(EnqueueResult.IGNORED_DUPLICATE_OR_STALE, s.enqueue(req(E1, 3, Priority.BACKFILL, 0), T0));
        assertEquals(EnqueueResult.IGNORED_DUPLICATE_OR_STALE, s.enqueue(req(E1, 2, Priority.BACKFILL, 0), T0));
        assertEquals(EnqueueResult.GENERATION_ADVANCED, s.enqueue(req(E1, 4, Priority.PUBLISH_REPAIR, 0), T0));
        var item = s.get(E1).orElseThrow();
        assertEquals(4, item.requestedGeneration());
        assertEquals(Priority.PUBLISH_REPAIR, item.priority(), "publish repair promotes a backfill item");
    }

    @Test
    @DisplayName("concurrent claimers: exactly one lease per item")
    void claimIsExclusiveUnderConcurrency() throws Exception {
        WorkStore s = newStore(8);
        s.enqueue(req(E1, 1, Priority.BACKFILL, 0), T0);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Optional<Lease>>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String worker = "worker-" + i;
            Callable<Optional<Lease>> c = () -> {
                start.await();
                return s.tryClaim(worker, T0, LEASE, 5);
            };
            results.add(pool.submit(c));
        }
        start.countDown();
        int won = 0;
        for (Future<Optional<Lease>> f : results) {
            won += f.get(10, TimeUnit.SECONDS).isPresent() ? 1 : 0;
        }
        pool.shutdown();
        assertEquals(1, won);
        assertEquals(1, s.get(E1).orElseThrow().fencingToken());
    }

    @Test
    @DisplayName("reclaim after expiry bumps the fencing token and fences out the previous owner")
    void fencing() {
        WorkStore s = newStore(2);
        s.enqueue(req(E1, 1, Priority.BACKFILL, 0), T0);
        Lease first = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        assertTrue(s.tryClaim("b", T0.plus(LEASE).minusMillis(1), LEASE, 5).isEmpty());
        Lease second = s.tryClaim("b", T0.plus(LEASE), LEASE, 5).orElseThrow();

        assertEquals(first.fencingToken() + 1, second.fencingToken());
        assertEquals(2, second.attempt(), "an expired lease counts as an attempt");
        assertEquals(CompletionResult.LEASE_LOST, s.complete(first, T0.plus(LEASE)));
        assertFalse(s.retryLater(first, T0, "x"));
        assertEquals(CompletionResult.COMPLETED, s.complete(second, T0.plus(LEASE)));
    }

    @Test
    @DisplayName("the fencing token, not the worker id, decides ownership (same id re-claims after a restart)")
    void fencingTokenNotOwnerIdDecides() {
        WorkStore s = newStore(2);
        s.enqueue(req(E1, 1, Priority.BACKFILL, 0), T0);
        Lease beforeRestart = s.tryClaim("pod-7", T0, LEASE, 5).orElseThrow();
        Lease afterRestart = s.tryClaim("pod-7", T0.plus(LEASE), LEASE, 5).orElseThrow();

        assertEquals(CompletionResult.LEASE_LOST, s.complete(beforeRestart, T0.plus(LEASE)));
        assertFalse(s.deadLetter(beforeRestart, "late"));
        assertEquals(Status.LEASED, s.get(E1).orElseThrow().status());
        assertEquals(CompletionResult.COMPLETED, s.complete(afterRestart, T0.plus(LEASE)));
    }

    @Test
    @DisplayName("permits bound live leases globally and are recovered when leases expire")
    void permits() {
        WorkStore s = newStore(2);
        for (int i = 0; i < 4; i++) {
            s.enqueue(req(new WorkKey("f", "e" + i), 1, Priority.BACKFILL, i), T0);
        }
        Lease l0 = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        s.tryClaim("b", T0, LEASE, 5).orElseThrow();
        assertTrue(s.tryClaim("c", T0, LEASE, 5).isEmpty(), "third concurrent lease must be refused");

        assertEquals(CompletionResult.COMPLETED, s.complete(l0, T0));
        assertTrue(s.tryClaim("c", T0, LEASE, 5).isPresent(), "completion frees a permit");
        assertTrue(s.tryClaim("d", T0, LEASE, 5).isEmpty());

        Instant later = T0.plus(LEASE);
        assertTrue(s.tryClaim("d", later, LEASE, 5).isPresent(), "expired leases free their permits");
    }

    @Test
    @DisplayName("completion for an older generation re-queues when a newer one was requested")
    void completionRequeuesNewerGeneration() {
        WorkStore s = newStore(2);
        s.enqueue(req(E1, 1, Priority.BACKFILL, 0), T0);
        Lease l = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        s.enqueue(req(E1, 2, Priority.PUBLISH_REPAIR, 0), T0);
        assertEquals(CompletionResult.REQUEUED_FOR_NEWER_GENERATION, s.complete(l, T0));
        var item = s.get(E1).orElseThrow();
        assertEquals(Status.PENDING, item.status());
        assertEquals(1, item.completedGeneration());
        assertEquals(2, s.tryClaim("a", T0, LEASE, 5).orElseThrow().generation());
    }

    @Test
    @DisplayName("dead letter is sticky against new requests and released only by replay")
    void deadLetterAndReplay() {
        WorkStore s = newStore(1);
        s.enqueue(req(E1, 1, Priority.BACKFILL, 0), T0);
        Lease l = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        assertTrue(s.deadLetter(l, "PERMANENT: corrupt file"));
        s.enqueue(req(E1, 2, Priority.PUBLISH_REPAIR, 0), T0);
        assertEquals(Status.DEAD, s.get(E1).orElseThrow().status());
        assertTrue(s.tryClaim("a", T0, LEASE, 5).isEmpty());

        assertTrue(s.replay(E1, T0));
        assertFalse(s.replay(E1, T0), "replay only applies to DEAD items");
        Lease again = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        assertEquals(1, again.attempt(), "replay resets the attempt budget");
        assertEquals(2, again.generation());
    }

    @Test
    @DisplayName("an expired lease on its final attempt is dead-lettered instead of re-claimed")
    void expiredFinalAttemptDeadLetters() {
        WorkStore s = newStore(1);
        s.enqueue(req(E1, 1, Priority.BACKFILL, 0), T0);
        s.tryClaim("a", T0, LEASE, 1).orElseThrow();
        assertTrue(s.tryClaim("b", T0.plus(LEASE), LEASE, 1).isEmpty());
        assertEquals(Status.DEAD, s.get(E1).orElseThrow().status());
    }

    @Test
    @DisplayName("claim order round-robins across firms and puts publish repairs before backfill")
    void fairnessAndPriority() {
        WorkStore s = newStore(1);
        for (int i = 0; i < 6; i++) {
            s.enqueue(req(new WorkKey("big-firm", "b" + i), 1, Priority.BACKFILL, i), T0);
        }
        s.enqueue(req(new WorkKey("small-firm", "s0"), 1, Priority.BACKFILL, 0), T0);
        s.enqueue(req(new WorkKey("small-firm", "s1"), 1, Priority.BACKFILL, 1), T0);
        s.enqueue(req(new WorkKey("other-firm", "p0"), 1, Priority.PUBLISH_REPAIR, 0), T0);

        List<String> order = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Lease l = s.tryClaim("w", T0, LEASE, 5).orElseThrow();
            order.add(l.key().engagementId());
            s.complete(l, T0);
        }
        assertEquals(List.of("p0", "b0", "s0", "b1", "s1"), order);
    }

    @Test
    @DisplayName("a publish promotes a queued backfill item without creating new work")
    void sameEpochHigherPriorityPromotes() {
        WorkStore s = newStore(1);
        WorkKey other = new WorkKey("firm-b", "eng-9");
        s.enqueue(req(other, 0, Priority.BACKFILL, 0), T0);
        s.enqueue(req(E1, 0, Priority.BACKFILL, 5), T0);
        assertEquals(EnqueueResult.PRIORITY_PROMOTED, s.enqueue(req(E1, 0, Priority.PUBLISH_REPAIR, 0), T0));
        assertEquals(EnqueueResult.IGNORED_DUPLICATE_OR_STALE, s.enqueue(req(E1, 0, Priority.PUBLISH_REPAIR, 0), T0));
        assertEquals(0, s.get(E1).orElseThrow().requestedGeneration());
        Lease first = s.tryClaim("w", T0, LEASE, 5).orElseThrow();
        assertEquals(E1, first.key(), "promoted item is claimed first");
        assertEquals(CompletionResult.COMPLETED, s.complete(first, T0));
        assertEquals(EnqueueResult.IGNORED_DUPLICATE_OR_STALE, s.enqueue(req(E1, 0, Priority.PUBLISH_REPAIR, 0), T0),
                "an epoch already verified needs no further work");
    }

    @Test
    @DisplayName("permit quarantine keeps a crashed lease's slot reserved beyond the lease")
    void permitQuarantine() {
        WorkStore s = newStore(1, Duration.ofMinutes(5));
        s.enqueue(req(E1, 0, Priority.BACKFILL, 0), T0);
        s.tryClaim("dead", T0, LEASE, 5).orElseThrow();
        assertTrue(s.tryClaim("b", T0.plus(LEASE), LEASE, 5).isEmpty());
        assertTrue(s.tryClaim("b", T0.plus(LEASE).plus(Duration.ofMinutes(5)), LEASE, 5).isPresent());
    }

    @Test
    @DisplayName("release race: a stale owner's release never frees the permit its replacement holds")
    void staleReleaseDoesNotFreeReplacementPermit() {
        WorkStore s = newStore(1);
        s.enqueue(req(E1, 0, Priority.BACKFILL, 0), T0);
        s.enqueue(req(new WorkKey("firm-z", "eng-2"), 0, Priority.BACKFILL, 9), T0);
        Lease stale = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        Instant later = T0.plus(LEASE);
        Lease replacement = s.tryClaim("b", later, LEASE, 5).orElseThrow();
        assertEquals(E1, replacement.key());

        assertEquals(CompletionResult.LEASE_LOST, s.complete(stale, later));
        assertFalse(s.retryLater(stale, later, "late"));
        assertFalse(s.deadLetter(stale, "late"));
        assertTrue(s.tryClaim("c", later, LEASE, 5).isEmpty(), "the single permit is still held by b");

        assertEquals(CompletionResult.COMPLETED, s.complete(replacement, later));
        assertTrue(s.tryClaim("c", later, LEASE, 5).isPresent());
    }

    @Test
    @DisplayName("concurrent claims from several store instances never exceed the permit count")
    void concurrentClaimsAcrossInstancesRespectPermits() throws Exception {
        WorkStore first = newStore(3);
        for (int i = 0; i < 12; i++) {
            first.enqueue(req(new WorkKey("f" + (i % 4), "e" + i), 0, Priority.BACKFILL, i / 4), T0);
        }
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            WorkStore instance = anotherInstance(first);
            String worker = "pod-" + t;
            results.add(pool.submit(() -> {
                start.await();
                int won = 0;
                for (int k = 0; k < 4; k++) {
                    won += instance.tryClaim(worker, T0, LEASE, 5).isPresent() ? 1 : 0;
                }
                return won;
            }));
        }
        start.countDown();
        int total = 0;
        for (Future<Integer> f : results) {
            total += f.get(20, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertEquals(3, total, "exactly C leases granted while none were released");
        assertEquals(3, first.listByStatus(Status.LEASED, 100).size());
    }

    @Test
    @DisplayName("retry with an unknown outcome keeps the permit until hold + quarantine; other items wait")
    void uncertainRetryHoldsPermit() {
        WorkStore s = newStore(1, Duration.ofSeconds(20));
        s.enqueue(req(E1, 0, Priority.BACKFILL, 0), T0);
        s.enqueue(req(new WorkKey("firm-z", "eng-2"), 0, Priority.BACKFILL, 1), T0);
        Lease l = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        Instant hold = T0.plusSeconds(150);
        assertTrue(s.retryLater(l, hold, "client timeout", hold));

        assertTrue(s.tryClaim("b", T0.plusSeconds(60), LEASE, 5).isEmpty());
        assertTrue(s.tryClaim("b", hold.plusSeconds(19), LEASE, 5).isEmpty(), "quarantine applies on top");
        assertTrue(s.tryClaim("b", hold.plusSeconds(20), LEASE, 5).isPresent());
    }

    @Test
    @DisplayName("dead-letter with an unknown outcome keeps the permit; with a confirmed outcome frees it")
    void deadLetterPermitRules() {
        WorkStore s = newStore(1);
        WorkKey e2 = new WorkKey("firm-z", "eng-2");
        WorkKey e3 = new WorkKey("firm-z", "eng-3");
        s.enqueue(req(E1, 0, Priority.BACKFILL, 0), T0);
        s.enqueue(req(e2, 0, Priority.BACKFILL, 1), T0);
        s.enqueue(req(e3, 0, Priority.BACKFILL, 2), T0);
        Lease l1 = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        assertTrue(s.deadLetter(l1, "PERMANENT: 404"));
        Lease l2 = s.tryClaim("a", T0, LEASE, 5).orElseThrow();
        assertEquals(e2, l2.key(), "confirmed termination freed the permit");
        assertTrue(s.deadLetter(l2, "RETRIES_EXHAUSTED: timeout", T0.plusSeconds(150)));
        assertTrue(s.tryClaim("a", T0.plusSeconds(149), LEASE, 5).isEmpty());
        assertEquals(e3, s.tryClaim("a", T0.plusSeconds(150), LEASE, 5).orElseThrow().key());
    }

    @Test
    @DisplayName("expired final-attempt lease goes to DEAD without bypassing the permit quarantine")
    void expiredFinalAttemptKeepsQuarantine() {
        WorkStore s = newStore(1, Duration.ofMinutes(5));
        WorkKey e2 = new WorkKey("firm-z", "eng-2");
        s.enqueue(req(E1, 0, Priority.BACKFILL, 0), T0);
        s.enqueue(req(e2, 0, Priority.BACKFILL, 1), T0);
        s.tryClaim("dead-pod", T0, LEASE, 1).orElseThrow();

        assertTrue(s.tryClaim("b", T0.plus(LEASE), LEASE, 1).isEmpty());
        assertEquals(Status.DEAD, s.get(E1).orElseThrow().status());
        assertTrue(s.tryClaim("b", T0.plus(LEASE).plusSeconds(299), LEASE, 1).isEmpty(), "still quarantined");
        assertEquals(e2, s.tryClaim("b", T0.plus(LEASE).plus(Duration.ofMinutes(5)), LEASE, 1).orElseThrow().key());
    }
}
