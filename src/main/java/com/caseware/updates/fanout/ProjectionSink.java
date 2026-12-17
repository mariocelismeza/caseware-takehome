package com.caseware.updates.fanout;

import com.caseware.updates.fanout.Downstream.EngagementTemplateState;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Writes an observation into the regional engagement projection. Must be idempotent and monotonic:
 * apply only if {@code templateStateRevision} is newer than what is stored (or the stored baseline is
 * still unknown). In DynamoDB this is one UpdateItem with
 * {@code ConditionExpression: attribute_not_exists(rev) OR rev < :rev}.
 *
 * <p>Because the merge is monotonic, the sink does not need the lease fencing token: any worker,
 * even one whose lease was lost, can only move the projection forward, never backwards.
 */
public interface ProjectionSink {

    enum ApplyResult {
        APPLIED,
        IGNORED_NOT_NEWER,
        /** Same revision, different template state: an inconsistency. The row keeps its trust state. */
        CONFLICT
    }

    ApplyResult apply(EngagementTemplateState observation);

    /**
     * Applies an observation produced by fan-out work for verification epoch {@code epoch}. An
     * implementation may only restore trust in a baseline if {@code epoch} is not older than the
     * row's current epoch (an observation started before the row became suspect must not clear it).
     */
    default ApplyResult applyVerified(EngagementTemplateState observation, long epoch) {
        return apply(observation);
    }

    /**
     * Reference in-memory projection (used by tests). Besides the monotonic merge rule it tracks
     * whether each engagement's baseline is trusted, which is what decides whether a publish needs any
     * slow work for it. In DynamoDB: one item per engagement plus a sparse GSI
     * {@code untrusted#templateId -> key} that contains only UNVERIFIED and SUSPECT rows.
     */
    final class InMemoryProjection
            implements ProjectionSink, PublishFanOutPlanner.AffectedEngagements, FanOutWorker.VerificationCheck {

        public enum Trust { UNVERIFIED, TRUSTED, SUSPECT }

        /** @param templateId null when not yet known (pre-existing engagement not loaded yet) */
        public record Row(WorkKey key, String templateId, String market, EngagementTemplateState state,
                Trust trust, long epoch, long trustedEpoch, long firmOrdinal) {}

        private final Map<WorkKey, Row> rows = new ConcurrentHashMap<>();

        /** Backfill seeding: insert-if-absent, never overwrites a row created by an event. */
        public boolean seedUnverified(WorkKey key, String templateIdOrNull, long firmOrdinal) {
            return rows.putIfAbsent(key,
                    new Row(key, templateIdOrNull, null, null, Trust.UNVERIFIED, 0, -1, firmOrdinal)) == null;
        }

        /** Reconciliation mismatch, revision anomaly or restore: stop trusting; returns the new epoch. */
        public long markSuspect(WorkKey key) {
            Row r = rows.computeIfPresent(key, (k, cur) -> new Row(k, cur.templateId(), cur.market(), cur.state(),
                    Trust.SUSPECT, cur.epoch() + 1, cur.trustedEpoch(), cur.firmOrdinal()));
            if (r == null) {
                throw new IllegalArgumentException("unknown engagement " + key);
            }
            return r.epoch();
        }

        /** Engagement-management event (create / decision applied): authoritative when newer. */
        @Override
        public ApplyResult apply(EngagementTemplateState incoming) {
            return merge(incoming, Long.MAX_VALUE, false);
        }

        /** Simulates the projector consuming an engagement-management event. */
        public ApplyResult applyEvent(EngagementTemplateState fromEvent) {
            return apply(fromEvent);
        }

        @Override
        public ApplyResult applyVerified(EngagementTemplateState observation, long epoch) {
            return merge(observation, epoch, true);
        }

        private ApplyResult merge(EngagementTemplateState in, long epoch, boolean confirmEqualRevision) {
            ApplyResult[] result = {ApplyResult.IGNORED_NOT_NEWER};
            rows.compute(in.key(), (k, cur) -> {
                if (cur == null) {
                    result[0] = ApplyResult.APPLIED;
                    return new Row(k, in.templateId(), in.market(), in, Trust.TRUSTED, 0, 0, 0);
                }
                long stored = cur.state() == null ? Long.MIN_VALUE : cur.state().templateStateRevision();
                boolean newer = in.templateStateRevision() > stored;
                boolean sameRevision = confirmEqualRevision && in.templateStateRevision() == stored;
                if (sameRevision && !cur.state().sameTemplateState(in)) {
                    // Equal revision but different state cannot both be true: never trust it. The worker
                    // dead-letters the item (UNRESOLVED_BASELINE) for an operator.
                    result[0] = ApplyResult.CONFLICT;
                    return cur;
                }
                boolean confirms = sameRevision;
                if (!newer && !confirms) {
                    return cur;
                }
                // Trust is restored only by an event, or by an observation made for the current epoch.
                boolean trustIt = epoch >= cur.epoch();
                if (!newer && !trustIt) {
                    return cur;
                }
                result[0] = ApplyResult.APPLIED;
                return new Row(k, in.templateId(), in.market(), newer ? in : cur.state(),
                        trustIt ? Trust.TRUSTED : cur.trust(), cur.epoch(),
                        trustIt ? cur.epoch() : cur.trustedEpoch(), cur.firmOrdinal());
            });
            return result[0];
        }

        @Override
        public boolean isVerified(WorkKey key, long epoch) {
            Row r = rows.get(key);
            return r != null && r.trust() == Trust.TRUSTED && r.trustedEpoch() >= epoch;
        }

        @Override
        public Page untrustedBaselines(String templateId, String market, String afterCursor, int limit) {
            List<Row> matching = rows.values().stream()
                    .filter(r -> r.trust() != Trust.TRUSTED)
                    .filter(r -> templateId.equals(r.templateId()))
                    .filter(r -> r.market() == null || r.market().equals(market))
                    .filter(r -> afterCursor == null || r.key().toString().compareTo(afterCursor) > 0)
                    .sorted(Comparator.comparing(r -> r.key().toString()))
                    .toList();
            List<Row> page = matching.subList(0, Math.min(limit, matching.size()));
            String next = matching.size() > limit ? page.get(page.size() - 1).key().toString() : null;
            return new Page(page.stream()
                    .map(r -> new Candidate(r.key(), r.epoch(), r.firmOrdinal())).toList(), next);
        }

        public Optional<EngagementTemplateState> get(WorkKey key) {
            return Optional.ofNullable(rows.get(key)).map(Row::state);
        }

        public Optional<Row> row(WorkKey key) {
            return Optional.ofNullable(rows.get(key));
        }
    }
}
