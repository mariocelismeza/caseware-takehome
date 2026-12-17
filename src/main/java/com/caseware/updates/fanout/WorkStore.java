package com.caseware.updates.fanout;

import com.caseware.updates.fanout.WorkModel.CompletionResult;
import com.caseware.updates.fanout.WorkModel.EnqueueResult;
import com.caseware.updates.fanout.WorkModel.Lease;
import com.caseware.updates.fanout.WorkModel.Status;
import com.caseware.updates.fanout.WorkModel.WorkItem;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Durable work ledger + lease coordinator. This is the only place where cross-worker safety lives;
 * the worker itself holds no locks that matter for correctness.
 *
 * <p>Every method is a single atomic conditional write (or a two-item transaction for claim and
 * release, which also touch a downstream-permit slot). The production adapter is DynamoDB
 * (ConditionExpression / TransactWriteItems); {@link JdbcWorkStore} is the executable reference
 * adapter used in tests, and {@link InMemoryWorkStore} is the fast fake.
 *
 * <p>Global downstream concurrency: the store owns {@code permits} slots. A claim succeeds only if
 * it atomically takes a free slot (empty or expired). The number of live leases therefore never
 * exceeds the agreed downstream limit, across any number of workers and restarts.
 */
public interface WorkStore {

    /**
     * Idempotent upsert. Duplicate or older-generation requests are ignored; a newer generation is
     * recorded and, if the item had completed, makes it pending again. DEAD items stay dead until
     * an operator replays them (no automatic resurrection of poison work).
     */
    EnqueueResult enqueue(WorkRequest request, Instant now);

    /**
     * Claims the most urgent due item (PENDING and due, or LEASED with an expired lease), ordered by
     * priority, then fairness rank, then due time. Increments the fencing token and attempt count.
     * An expired lease already at {@code maxAttempts} is dead-lettered instead of re-claimed; its permit
     * is NOT freed early (the operation's end is unknown, so the quarantined expiry stands).
     */
    Optional<Lease> tryClaim(String workerId, Instant now, Duration leaseDuration, int maxAttempts);

    /** Records completion for the lease's generation. Conditional on owner + fencing token. */
    CompletionResult complete(Lease lease, Instant now);

    /**
     * Releases the lease and schedules the next attempt. False if the lease was lost.
     *
     * @param holdPermitUntil null when the downstream operation is known to have ended (it answered,
     *     or was never started): the permit is freed now. Otherwise the outcome is unknown (client
     *     timeout, connection loss) and the server may still be working: the permit stays reserved
     *     until {@code holdPermitUntil + permitQuarantine}.
     */
    boolean retryLater(Lease lease, Instant nextAttemptAt, String error, Instant holdPermitUntil);

    /** Moves the item to DEAD (the dead-letter state). Same permit rule as {@link #retryLater}. */
    boolean deadLetter(Lease lease, String reason, Instant holdPermitUntil);

    /** Termination confirmed: frees the permit immediately. */
    default boolean retryLater(Lease lease, Instant nextAttemptAt, String error) {
        return retryLater(lease, nextAttemptAt, error, null);
    }

    /** Termination confirmed: frees the permit immediately. */
    default boolean deadLetter(Lease lease, String reason) {
        return deadLetter(lease, reason, null);
    }

    /** Operator replay: DEAD -> PENDING with a fresh attempt budget. */
    boolean replay(WorkKey key, Instant now);

    Optional<WorkItem> get(WorkKey key);

    List<WorkItem> listByStatus(Status status, int limit);
}
