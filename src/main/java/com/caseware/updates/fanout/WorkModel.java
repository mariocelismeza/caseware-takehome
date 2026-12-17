package com.caseware.updates.fanout;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Value types shared by the work store and the worker. Kept in one file on purpose: they are the
 * contract, and reviewers should be able to read the whole contract in one place.
 */
public final class WorkModel {
    private WorkModel() {}

    /**
     * Durable identity of one unit of fan-out work: "establish the trusted template baseline of this
     * engagement". One item per engagement; repeated requests coalesce onto it.
     */
    public record WorkKey(String firmId, String engagementId) {
        public WorkKey {
            requireText(firmId, "firmId");
            requireText(engagementId, "engagementId");
        }

        @Override
        public String toString() {
            return firmId + "/" + engagementId;
        }
    }

    /** Lower value = claimed first. Publish-triggered repairs must not queue behind backfill. */
    public enum Priority {
        PUBLISH_REPAIR(0), RECONCILIATION(1), BACKFILL(2);

        public final int rank;

        Priority(int rank) {
            this.rank = rank;
        }
    }

    /**
     * A request to (re)verify an engagement.
     *
     * @param generation the engagement's <em>verification epoch</em>: bumped by the projection each time it
     *     stops trusting the engagement's baseline (seeded, suspect, restored). Requests for the same
     *     epoch coalesce; an older epoch never regresses a newer one. It is deliberately not the
     *     publication sequence: a publish does not change an engagement's baseline, so a second publish
     *     must not cause a second 60 s load.
     * @param fairnessRank position of this engagement within its firm's batch (0,1,2,...). Ordering by
     *     rank round-robins across firms so a 40,000-engagement firm cannot starve a 40-engagement one.
     */
    public record WorkRequest(WorkKey key, long generation, Priority priority, long fairnessRank) {
        public WorkRequest {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(priority, "priority");
            if (generation < 0 || fairnessRank < 0) {
                throw new IllegalArgumentException("generation and fairnessRank must be >= 0");
            }
        }
    }

    public enum Status { PENDING, LEASED, COMPLETED, DEAD }

    /** Durable state of one work item, as stored. */
    public record WorkItem(
            WorkKey key,
            Status status,
            long requestedGeneration,
            long completedGeneration,
            Priority priority,
            long fairnessRank,
            int attempts,
            Instant nextAttemptAt,
            String leaseOwner,
            Instant leaseExpiresAt,
            long fencingToken,
            String lastError) {}

    /**
     * Proof of exclusive ownership of a work item. Every mutation made with a lease is conditional
     * on {@code (leaseOwner, fencingToken)} still matching the stored item, so a worker whose lease
     * was taken over can no longer change anything.
     *
     * @param generation the requested generation captured at claim time; completion is recorded
     *     for this generation only.
     * @param attempt 1-based attempt number (lease expiries count as attempts, so a poison item that
     *     crashes its worker is eventually dead-lettered instead of looping forever).
     */
    public record Lease(
            WorkKey key, String owner, long fencingToken, long generation, int attempt, Instant expiresAt) {

        /**
         * Stable across retries and across workers for the same logical work; changes per generation.
         * Region scope is implicit: each region has its own ledger, permits and downstream endpoint.
         */
        public String idempotencyKey() {
            return "verify-baseline:" + key.firmId() + ":" + key.engagementId() + ":gen-" + generation;
        }

        /** Latest instant at which a downstream call for this lease may still be in progress. */
        public Instant callDeadline(Duration safetyMargin) {
            return expiresAt.minus(safetyMargin);
        }
    }

    public enum EnqueueResult {
        CREATED,
        GENERATION_ADVANCED,
        /** Same epoch, more urgent priority (e.g. a publish promotes a queued backfill item): no new work. */
        PRIORITY_PROMOTED,
        IGNORED_DUPLICATE_OR_STALE
    }

    public enum CompletionResult { COMPLETED, REQUEUED_FOR_NEWER_GENERATION, LEASE_LOST }

    /** Worker tuning. Invariant: a lease must outlive the longest possible downstream call. */
    public record WorkerConfig(
            String workerId,
            int maxInFlight,
            Duration callTimeout,
            Duration leaseDuration,
            Duration leaseSafetyMargin,
            int maxAttempts) {
        public WorkerConfig {
            requireText(workerId, "workerId");
            if (maxInFlight < 1 || maxAttempts < 1) {
                throw new IllegalArgumentException("maxInFlight and maxAttempts must be >= 1");
            }
            if (leaseDuration.compareTo(callTimeout.plus(leaseSafetyMargin)) <= 0) {
                throw new IllegalArgumentException(
                        "leaseDuration must exceed callTimeout + safety margin, otherwise a second worker "
                                + "can claim the item while the first call is still running");
            }
        }

        /**
         * Production-shaped defaults for a ~60 s downstream call. Local in-flight (64, virtual
         * threads, I/O-bound) is deliberately above the regional permit count C (modelled as 50), so
         * the global permits, not the task count, are the binding limit.
         */
        public static WorkerConfig defaults(String workerId) {
            return new WorkerConfig(
                    workerId, 64, Duration.ofSeconds(90), Duration.ofMinutes(3), Duration.ofSeconds(30), 6);
        }
    }

    static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
