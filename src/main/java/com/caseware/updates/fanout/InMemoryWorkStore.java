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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Fast fake of the work store for unit tests. The single lock stands in for the database's atomic
 * conditional writes / transactions; it is the <em>database</em> being simulated, not worker-side
 * coordination. Cross-process behaviour is demonstrated by {@link JdbcWorkStore} running the same
 * contract tests against a real SQL database with separate connections.
 */
public final class InMemoryWorkStore implements WorkStore {

    private static final Comparator<WorkItem> CLAIM_ORDER = Comparator
            .comparingInt((WorkItem i) -> i.priority().rank)
            .thenComparingLong(WorkItem::fairnessRank)
            .thenComparing(InMemoryWorkStore::dueAt)
            .thenComparing(i -> i.key().toString());

    private record Permit(WorkKey holder, long fencingToken, Instant expiresAt) {
        boolean isFree(Instant now) {
            return holder == null || !expiresAt.isAfter(now);
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<WorkKey, WorkItem> items = new HashMap<>();
    private final Permit[] permits;
    private final Duration permitQuarantine;

    /** Store with no permit quarantine (permit reusable as soon as its lease expires). */
    public InMemoryWorkStore(int downstreamPermits) {
        this(downstreamPermits, Duration.ZERO);
    }

    /**
     * @param permitQuarantine extra time a permit stays reserved after its lease expires without an
     *     explicit release (crash or hang). Set it to the downstream's hard maximum runtime T_max so a
     *     slot is not reused while an abandoned server-side operation may still be running.
     */
    public InMemoryWorkStore(int downstreamPermits, Duration permitQuarantine) {
        if (downstreamPermits < 1 || permitQuarantine.isNegative()) {
            throw new IllegalArgumentException("downstreamPermits must be >= 1, quarantine >= 0");
        }
        this.permitQuarantine = permitQuarantine;
        permits = new Permit[downstreamPermits];
        for (int i = 0; i < permits.length; i++) {
            permits[i] = new Permit(null, 0, Instant.EPOCH);
        }
    }

    @Override
    public EnqueueResult enqueue(WorkRequest r, Instant now) {
        lock.lock();
        try {
            WorkItem cur = items.get(r.key());
            if (cur == null) {
                items.put(r.key(), new WorkItem(r.key(), Status.PENDING, r.generation(), -1, r.priority(),
                        r.fairnessRank(), 0, now, null, null, 0, null));
                return EnqueueResult.CREATED;
            }
            boolean promote = r.priority().rank < cur.priority().rank;
            if (r.generation() < cur.requestedGeneration()) {
                return EnqueueResult.IGNORED_DUPLICATE_OR_STALE;
            }
            if (r.generation() == cur.requestedGeneration()) {
                boolean open = cur.status() == Status.PENDING || cur.status() == Status.LEASED;
                if (!(promote && open)) {
                    return EnqueueResult.IGNORED_DUPLICATE_OR_STALE;
                }
                items.put(r.key(), new WorkItem(cur.key(), cur.status(), cur.requestedGeneration(),
                        cur.completedGeneration(), r.priority(), r.fairnessRank(), cur.attempts(),
                        cur.nextAttemptAt(), cur.leaseOwner(), cur.leaseExpiresAt(), cur.fencingToken(),
                        cur.lastError()));
                return EnqueueResult.PRIORITY_PROMOTED;
            }
            boolean reopen = cur.status() == Status.COMPLETED;
            items.put(r.key(), new WorkItem(cur.key(),
                    reopen ? Status.PENDING : cur.status(),
                    r.generation(), cur.completedGeneration(),
                    promote ? r.priority() : cur.priority(),
                    promote ? r.fairnessRank() : cur.fairnessRank(),
                    reopen ? 0 : cur.attempts(),
                    reopen ? now : cur.nextAttemptAt(),
                    cur.leaseOwner(), cur.leaseExpiresAt(), cur.fencingToken(), cur.lastError()));
            return EnqueueResult.GENERATION_ADVANCED;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Lease> tryClaim(String workerId, Instant now, Duration leaseDuration, int maxAttempts) {
        lock.lock();
        try {
            List<WorkItem> due = items.values().stream()
                    .filter(i -> isClaimable(i, now))
                    .sorted(CLAIM_ORDER)
                    .toList();
            for (WorkItem item : due) {
                if (item.status() == Status.LEASED && item.attempts() >= maxAttempts) {
                    // Poison item: its worker died on every attempt. Dead-letter, do not re-run. The permit
                    // keeps its quarantined expiry: whether that last operation ended is unknown.
                    items.put(item.key(), withoutLease(item, Status.DEAD, item.nextAttemptAt(),
                            "LEASE_EXPIRED on final attempt " + item.attempts() + " (worker crash/hang)"));
                    continue;
                }
                int slot = freePermit(now);
                if (slot < 0) {
                    return Optional.empty(); // global downstream limit reached
                }
                long token = item.fencingToken() + 1;
                Instant expires = now.plus(leaseDuration);
                permits[slot] = new Permit(item.key(), token, expires.plus(permitQuarantine));
                WorkItem leased = new WorkItem(item.key(), Status.LEASED, item.requestedGeneration(),
                        item.completedGeneration(), item.priority(), item.fairnessRank(),
                        item.attempts() + 1, item.nextAttemptAt(), workerId, expires, token, item.lastError());
                items.put(item.key(), leased);
                return Optional.of(new Lease(item.key(), workerId, token, item.requestedGeneration(),
                        leased.attempts(), expires));
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public CompletionResult complete(Lease lease, Instant now) {
        lock.lock();
        try {
            WorkItem cur = items.get(lease.key());
            if (!ownedBy(cur, lease)) {
                return CompletionResult.LEASE_LOST;
            }
            releasePermit(lease.key(), lease.fencingToken());
            long completedGen = Math.max(cur.completedGeneration(), lease.generation());
            boolean newer = cur.requestedGeneration() > lease.generation();
            items.put(cur.key(), new WorkItem(cur.key(), newer ? Status.PENDING : Status.COMPLETED,
                    cur.requestedGeneration(), completedGen, cur.priority(), cur.fairnessRank(),
                    newer ? 0 : cur.attempts(), now, null, null, cur.fencingToken(), null));
            return newer ? CompletionResult.REQUEUED_FOR_NEWER_GENERATION : CompletionResult.COMPLETED;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean retryLater(Lease lease, Instant nextAttemptAt, String error, Instant holdPermitUntil) {
        return transitionOwned(lease, Status.PENDING, nextAttemptAt, error, holdPermitUntil);
    }

    @Override
    public boolean deadLetter(Lease lease, String reason, Instant holdPermitUntil) {
        return transitionOwned(lease, Status.DEAD, null, reason, holdPermitUntil);
    }

    @Override
    public boolean replay(WorkKey key, Instant now) {
        lock.lock();
        try {
            WorkItem cur = items.get(key);
            if (cur == null || cur.status() != Status.DEAD) {
                return false;
            }
            items.put(key, new WorkItem(key, Status.PENDING, cur.requestedGeneration(),
                    cur.completedGeneration(), cur.priority(), cur.fairnessRank(), 0, now, null, null,
                    cur.fencingToken(), "REPLAYED after: " + cur.lastError()));
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<WorkItem> get(WorkKey key) {
        lock.lock();
        try {
            return Optional.ofNullable(items.get(key));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<WorkItem> listByStatus(Status status, int limit) {
        lock.lock();
        try {
            return items.values().stream().filter(i -> i.status() == status)
                    .sorted(CLAIM_ORDER).limit(limit).toList();
        } finally {
            lock.unlock();
        }
    }

    private boolean transitionOwned(Lease lease, Status to, Instant nextAttemptAt, String error, Instant hold) {
        lock.lock();
        try {
            WorkItem cur = items.get(lease.key());
            if (!ownedBy(cur, lease)) {
                return false;
            }
            if (hold == null) {
                releasePermit(lease.key(), lease.fencingToken());
            } else {
                holdPermit(lease.key(), lease.fencingToken(), hold.plus(permitQuarantine));
            }
            items.put(cur.key(), withoutLease(cur, to,
                    nextAttemptAt == null ? cur.nextAttemptAt() : nextAttemptAt, error));
            return true;
        } finally {
            lock.unlock();
        }
    }

    private static boolean ownedBy(WorkItem cur, Lease lease) {
        return cur != null && cur.status() == Status.LEASED
                && lease.owner().equals(cur.leaseOwner()) && cur.fencingToken() == lease.fencingToken();
    }

    private static boolean isClaimable(WorkItem i, Instant now) {
        return (i.status() == Status.PENDING && !i.nextAttemptAt().isAfter(now))
                || (i.status() == Status.LEASED && !i.leaseExpiresAt().isAfter(now));
    }

    private static Instant dueAt(WorkItem i) {
        return i.status() == Status.LEASED ? i.leaseExpiresAt() : i.nextAttemptAt();
    }

    private static WorkItem withoutLease(WorkItem cur, Status to, Instant next, String error) {
        return new WorkItem(cur.key(), to, cur.requestedGeneration(), cur.completedGeneration(),
                cur.priority(), cur.fairnessRank(), cur.attempts(), next, null, null,
                cur.fencingToken(), error);
    }

    private int freePermit(Instant now) {
        for (int i = 0; i < permits.length; i++) {
            if (permits[i].isFree(now)) {
                return i;
            }
        }
        return -1;
    }

    private void holdPermit(WorkKey key, long fencingToken, Instant until) {
        for (int i = 0; i < permits.length; i++) {
            if (key.equals(permits[i].holder()) && permits[i].fencingToken() == fencingToken) {
                permits[i] = new Permit(key, fencingToken, until);
            }
        }
    }

    private void releasePermit(WorkKey key, long fencingToken) {
        for (int i = 0; i < permits.length; i++) {
            if (key.equals(permits[i].holder()) && permits[i].fencingToken() == fencingToken) {
                permits[i] = new Permit(null, 0, Instant.EPOCH);
            }
        }
    }
}
