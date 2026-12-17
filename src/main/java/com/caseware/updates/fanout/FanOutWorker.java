package com.caseware.updates.fanout;

import com.caseware.updates.fanout.Downstream.EngagementTemplateState;
import com.caseware.updates.fanout.Downstream.PermanentDownstreamException;
import com.caseware.updates.fanout.Downstream.TransientDownstreamException;
import com.caseware.updates.fanout.WorkModel.CompletionResult;
import com.caseware.updates.fanout.WorkModel.Lease;
import com.caseware.updates.fanout.WorkModel.WorkerConfig;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Template-publish fan-out worker. Claims per-engagement work from the durable {@link WorkStore},
 * calls the slow downstream once per item, merges the result monotonically into the projection,
 * then records completion conditionally on its lease.
 *
 * <p>Delivery is at-least-once: a crash between "downstream succeeded" and "completion recorded"
 * means another worker repeats the call after the lease expires. That repeat is safe because the
 * downstream call is a read keyed by a stable idempotency key and the projection merge is monotonic.
 * There is no exactly-once execution here, and none is claimed.
 *
 * <p>Concurrency, stated precisely:
 * <ul>
 *   <li><b>Durable permit ownership</b> per region is at most C (store-enforced, unconditional).</li>
 *   <li><b>Calls started</b> by this worker happen only while its lease has enough budget left: a call
 *       is not started unless {@code now + callTimeout <= lease.expiresAt - safetyMargin}.</li>
 *   <li><b>Actual server-side operations</b> are at most C only if the downstream honours the
 *       request deadline (or a hard max runtime covered by the permit quarantine). A client timeout
 *       does not cancel server-side work; fencing stops stale <em>writes</em>, not in-flight reads.</li>
 * </ul>
 * {@code maxInFlight} bounds this process (and therefore the executor queue).
 *
 * <p>Only {@link Exception}s are handled. An {@link Error} (OOM, or a simulated crash in tests)
 * propagates and leaves the lease to expire, exactly like a process death.
 */
public final class FanOutWorker {
    private static final Logger LOG = Logger.getLogger(FanOutWorker.class.getName());

    public enum Outcome {
        COMPLETED, REQUEUED, RETRY_SCHEDULED, DEAD_LETTERED, LEASE_LOST,
        /** Baseline already verified at this epoch (e.g. by an organic open): no downstream call. */
        SKIPPED_ALREADY_VERIFIED,
        /** Lease budget too short to start the call safely: released without calling. */
        NOT_STARTED_DEADLINE
    }

    /** Lets the worker skip work the projection has already satisfied. */
    @FunctionalInterface
    public interface VerificationCheck {
        boolean isVerified(com.caseware.updates.fanout.WorkModel.WorkKey key, long epoch);

        VerificationCheck NEVER = (key, epoch) -> false;
    }

    private final WorkerConfig config;
    private final WorkStore store;
    private final Downstream downstream;
    private final ProjectionSink projection;
    private final BackoffPolicy backoff;
    private final Clock clock;
    private final Executor executor;
    private final Semaphore localSlots;
    private final VerificationCheck verificationCheck;

    public FanOutWorker(
            WorkerConfig config,
            WorkStore store,
            Downstream downstream,
            ProjectionSink projection,
            BackoffPolicy backoff,
            Clock clock,
            Executor executor) {
        this(config, store, downstream, projection, backoff, clock, executor, VerificationCheck.NEVER);
    }

    public FanOutWorker(
            WorkerConfig config,
            WorkStore store,
            Downstream downstream,
            ProjectionSink projection,
            BackoffPolicy backoff,
            Clock clock,
            Executor executor,
            VerificationCheck verificationCheck) {
        this.verificationCheck = verificationCheck;
        this.config = config;
        this.store = store;
        this.downstream = downstream;
        this.projection = projection;
        this.backoff = backoff;
        this.clock = clock;
        this.executor = executor;
        this.localSlots = new Semaphore(config.maxInFlight());
    }

    /**
     * Claims work while local capacity remains and dispatches it to the executor. In production this
     * runs in a loop with a short idle sleep and a virtual-thread executor; tests call it directly.
     *
     * @return number of items dispatched
     */
    public int pollOnce() {
        int dispatched = 0;
        while (localSlots.tryAcquire()) {
            Optional<Lease> claimed;
            try {
                claimed = store.tryClaim(
                        config.workerId(), clock.instant(), config.leaseDuration(), config.maxAttempts());
            } catch (RuntimeException e) {
                localSlots.release();
                throw e;
            }
            if (claimed.isEmpty()) {
                localSlots.release();
                break;
            }
            Lease lease = claimed.get();
            try {
                executor.execute(() -> {
                    try {
                        process(lease);
                    } finally {
                        localSlots.release();
                    }
                });
                dispatched++;
            } catch (RejectedExecutionException e) {
                // Shutting down: do not process. The lease expires and another worker recovers it.
                localSlots.release();
                LOG.log(Level.WARNING, "executor rejected lease for " + lease.key(), e);
                break;
            }
        }
        return dispatched;
    }

    /** Processes one leased item to a terminal outcome for this attempt. */
    public Outcome process(Lease lease) {
        Instant now = clock.instant();
        if (verificationCheck.isVerified(lease.key(), lease.generation())) {
            return completed(store.complete(lease, now), lease, Outcome.SKIPPED_ALREADY_VERIFIED);
        }
        Instant deadline = lease.callDeadline(config.leaseSafetyMargin());
        if (now.plus(config.callTimeout()).isAfter(deadline)) {
            // Stalled between claim and call (queueing, GC pause). Starting now could outlive the lease
            // and overlap a replacement worker, so give the item back without calling.
            return store.retryLater(lease, now, "NOT_STARTED: lease budget exhausted before call")
                    ? Outcome.NOT_STARTED_DEADLINE
                    : lost(lease, "retryLater");
        }
        Downstream.Request request = new Downstream.Request(
                lease.key(), lease.idempotencyKey(), lease.fencingToken(), deadline, config.callTimeout());
        boolean callReturned = false;
        try {
            EngagementTemplateState observed = downstream.readTemplateState(request);
            callReturned = true;
            if (!observed.key().equals(lease.key())) {
                throw new PermanentDownstreamException("downstream answered for a different engagement");
            }
            // Monotonic merge: safe even if our lease was lost meanwhile (cannot move state backwards).
            ProjectionSink.ApplyResult merged = projection.applyVerified(observed, lease.generation());
            if (merged == ProjectionSink.ApplyResult.CONFLICT) {
                // Same revision, different template state: handled explicitly, whatever the row's trust is
                // now (an event may have restored it while the call was in flight). Operator recovery path.
                return store.deadLetter(lease, "UNRESOLVED_BASELINE: conflict: observed revision "
                        + observed.templateStateRevision() + " contradicts the projected state at the same revision")
                        ? Outcome.DEAD_LETTERED
                        : lost(lease, "deadLetter");
            }
            if (verificationCheck != VerificationCheck.NEVER
                    && !verificationCheck.isVerified(lease.key(), lease.generation())) {
                // E.g. the engagement reports an OLDER revision than the projection holds (restore from
                // backup, out-of-band edit). Completing would hide it forever; park it for an operator.
                return store.deadLetter(lease, "UNRESOLVED_BASELINE: observed revision "
                        + observed.templateStateRevision() + " did not establish a trusted baseline")
                        ? Outcome.DEAD_LETTERED
                        : lost(lease, "deadLetter");
            }
            return completed(store.complete(lease, clock.instant()), lease, Outcome.COMPLETED);
        } catch (PermanentDownstreamException e) {
            // The downstream answered: termination confirmed, permit freed.
            return store.deadLetter(lease, "PERMANENT: " + e.getMessage())
                    ? Outcome.DEAD_LETTERED
                    : lost(lease, "deadLetter");
        } catch (TransientDownstreamException e) {
            return retryOrDeadLetter(lease, "TRANSIENT: " + e.getMessage(), e.retryAfter(),
                    e.terminationConfirmed() ? null : deadline);
        } catch (RuntimeException e) {
            // Unknown failure. If it came from the call itself, the server-side outcome is unknown too.
            return retryOrDeadLetter(lease, "UNEXPECTED: " + e, Optional.empty(), callReturned ? null : deadline);
        }
    }

    private Outcome completed(CompletionResult result, Lease lease, Outcome onSuccess) {
        return switch (result) {
            case COMPLETED -> onSuccess;
            case REQUEUED_FOR_NEWER_GENERATION -> Outcome.REQUEUED;
            case LEASE_LOST -> lost(lease, "complete");
        };
    }

    /** @param holdPermitUntil null if the downstream operation is known to have ended */
    private Outcome retryOrDeadLetter(Lease lease, String error, Optional<java.time.Duration> retryAfter,
            Instant holdPermitUntil) {
        if (lease.attempt() >= config.maxAttempts()) {
            return store.deadLetter(lease, "RETRIES_EXHAUSTED after " + lease.attempt() + ": " + error,
                    holdPermitUntil) ? Outcome.DEAD_LETTERED : lost(lease, "deadLetter");
        }
        Instant next = clock.instant().plus(backoff.delayAfter(lease.attempt(), retryAfter));
        if (holdPermitUntil != null && next.isBefore(holdPermitUntil)) {
            next = holdPermitUntil; // no second operation for this engagement while one may still run
        }
        return store.retryLater(lease, next, error, holdPermitUntil)
                ? Outcome.RETRY_SCHEDULED
                : lost(lease, "retryLater");
    }

    private Outcome lost(Lease lease, String operation) {
        // Expected when this worker stalled past its lease and another worker took over.
        LOG.warning(() -> "lease lost on " + operation + " for " + lease.key()
                + " (fencing token " + lease.fencingToken() + ")");
        return Outcome.LEASE_LOST;
    }

    public WorkerConfig config() {
        return config;
    }
}
