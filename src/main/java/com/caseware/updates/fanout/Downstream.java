package com.caseware.updates.fanout;

import com.caseware.updates.fanout.WorkModel.WorkKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import com.caseware.updates.lifecycle.UpdateEligibility.OfferKey;

/**
 * Contract with the engagement-management team's "read template state" operation: rehydrate the
 * engagement (~60 s, hard constraint) and report which template version is actually applied.
 *
 * <p>Capacity contract (needed for the strict bound on <em>actual</em> concurrent loads; see README):
 * <ul>
 *   <li>Requests carry an absolute {@code deadline}. The downstream rejects a request that arrives
 *       after its deadline and never works on one past {@code deadline}, or at most a documented
 *       hard maximum runtime T_max, which the work store's permit quarantine must be at least.</li>
 * </ul>
 * A client-side timeout alone does not cancel server-side work; without this contract the
 * permit count bounds durable permit ownership and calls <em>started</em> by live leases, not
 * operations still running on the server.
 *
 * <p>Idempotency contract we require from the owning team:
 * <ul>
 *   <li>The operation has no business side effects on the engagement (it is a read).</li>
 *   <li>Calls carrying the same {@code idempotencyKey} within 24 h return the cached result
 *       without rehydrating again, so a retry after a worker crash costs no extra capacity.</li>
 *   <li>Calls carrying a {@code fencingToken} lower than one already seen for the same engagement
 *       may be rejected as permanent ({@link PermanentDownstreamException}).</li>
 *   <li>Over-capacity is signalled with HTTP 429 / Retry-After, mapped to
 *       {@link TransientDownstreamException} with {@code retryAfter}.</li>
 * </ul>
 * If the owning team cannot cache by key, duplicates after a crash cost one extra load (capacity),
 * but still produce no duplicate business effect because the result is merged monotonically.
 */
public interface Downstream {

    EngagementTemplateState readTemplateState(Request request);

    /**
     * @param deadline absolute instant after which the downstream must not start or continue work
     * @param timeout client-side timeout, never later than {@code deadline}
     */
    record Request(WorkKey key, String idempotencyKey, long fencingToken, Instant deadline, Duration timeout) {}

    /**
     * What engagement management reports after loading the engagement.
     *
     * @param templateStateRevision per-engagement counter incremented by engagement management on
     *     every template-state change (create, accept, decline). It orders observations against
     *     events, so an observation taken before a later decision can never overwrite it.
     * @param declinedOffers decisions already recorded in the engagement (including ones made before
     *     this feature existed), so a backfilled engagement is not re-offered an update it declined.
     */
    record EngagementTemplateState(
            WorkKey key,
            String templateId,
            String market,
            String appliedVersionId,
            String appliedContentHash,
            long templateStateRevision,
            Instant observedAt,
            Set<OfferKey> declinedOffers) {
        public EngagementTemplateState {
            declinedOffers = declinedOffers == null ? Set.of() : Set.copyOf(declinedOffers);
        }

        /** Observation without recorded declines. */
        public EngagementTemplateState(WorkKey key, String templateId, String market, String appliedVersionId,
                String appliedContentHash, long templateStateRevision, Instant observedAt) {
            this(key, templateId, market, appliedVersionId, appliedContentHash, templateStateRevision, observedAt,
                    Set.of());
        }

        /** Same template state (identity, market, applied version, content, declines), ignoring when observed. */
        public boolean sameTemplateState(EngagementTemplateState o) {
            return templateId.equals(o.templateId) && market.equals(o.market)
                    && appliedVersionId.equals(o.appliedVersionId)
                    && appliedContentHash.equals(o.appliedContentHash)
                    && declinedOffers.equals(o.declinedOffers);
        }
    }

    /**
     * Retryable failure. Two kinds, because they release capacity differently:
     * <ul>
     *   <li><b>termination confirmed</b>: the downstream answered (5xx, 429 with Retry-After), so
     *       it is not working on this request any more; the permit is freed at once;</li>
     *   <li><b>outcome unknown</b>: client timeout or lost connection; the server may still be working
     *       until the request deadline, so the permit stays reserved until then (plus quarantine).</li>
     * </ul>
     */
    final class TransientDownstreamException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Duration retryAfter;
        private final boolean terminationConfirmed;

        /** The downstream answered with a retryable error: termination confirmed. */
        public TransientDownstreamException(String message, Duration retryAfter) {
            this(message, retryAfter, true);
        }

        private TransientDownstreamException(String message, Duration retryAfter, boolean confirmed) {
            super(message);
            this.retryAfter = retryAfter;
            this.terminationConfirmed = confirmed;
        }

        /** Client timeout, reset connection, interrupted call: server-side state unknown. */
        public static TransientDownstreamException outcomeUnknown(String message) {
            return new TransientDownstreamException(message, null, false);
        }

        public Optional<Duration> retryAfter() {
            return Optional.ofNullable(retryAfter);
        }

        public boolean terminationConfirmed() {
            return terminationConfirmed;
        }
    }

    /** Engagement deleted, wrong region, corrupt file, stale fencing token. Never retried. */
    final class PermanentDownstreamException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public PermanentDownstreamException(String message) {
            super(message);
        }
    }
}
