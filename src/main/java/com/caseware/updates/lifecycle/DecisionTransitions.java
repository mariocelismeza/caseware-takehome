package com.caseware.updates.lifecycle;

import com.caseware.updates.lifecycle.DecisionValidator.Decision;
import com.caseware.updates.lifecycle.UpdateEligibility.EngagementBaseline;
import com.caseware.updates.lifecycle.UpdateEligibility.OfferKey;
import com.caseware.updates.lifecycle.UpdateEligibility.PendingDecision;
import java.util.Set;

/**
 * Projection-side state transitions for a user decision. It separates three things that are easy to
 * conflate: the user's <em>intent</em> (request accepted for processing), engagement management's
 * <em>confirmation</em> ({@code DecisionApplied}), and <em>failure</em> ({@code DecisionFailed}).
 * The applied baseline moves only on confirmation; applying template content itself is out of scope.
 *
 * <p>Concurrency: at most one pending decision per engagement (a conditional write on
 * {@code attribute_not_exists(pendingDecision)} in DynamoDB). Late, duplicate and out-of-order
 * confirmations are ordered by {@code templateStateRevision}.
 */
public final class DecisionTransitions {

    public enum RequestResult {
        ACCEPTED_FOR_PROCESSING,
        /** Same request id retried (double click, client retry): no second decision. */
        DUPLICATE_REQUEST,
        /** Another user's decision on this engagement is still being applied. */
        DECISION_IN_PROGRESS,
        STALE_BASELINE,
        TARGET_WITHDRAWN,
        TARGET_CONTENT_MISMATCH,
        TARGET_NOT_ELIGIBLE
    }

    public record Transition(EngagementBaseline state, RequestResult result) {}

    /**
     * Emitted by engagement management (outbox) after it durably applied or recorded the decision. It
     * carries the engagement's complete resulting template state, not a delta, so applying the newest
     * revision is correct even when older events arrive later or never.
     *
     * @param appliedVersionIdAfter authoritative applied version after this decision
     * @param declinedOffersAfter authoritative set of declined offers after this decision
     */
    public record DecisionApplied(
            String requestId, Decision decision, OfferKey offer, String appliedVersionIdAfter,
            Set<OfferKey> declinedOffersAfter, long templateStateRevision) {}

    /** Emitted when engagement management rejected or failed the decision (e.g. its own CAS lost). */
    public record DecisionFailed(String requestId, String reason) {}

    private final DecisionValidator validator;

    public DecisionTransitions(DecisionValidator validator) {
        this.validator = validator;
    }

    public Transition request(EngagementBaseline s, PendingDecision p) {
        if (s.pendingDecision() != null) {
            return new Transition(s, s.pendingDecision().requestId().equals(p.requestId())
                    ? RequestResult.DUPLICATE_REQUEST
                    : RequestResult.DECISION_IN_PROGRESS);
        }
        DecisionValidator.Result v = validator.validate(s.templateId(), s.appliedVersionId(), p.offer(), p.decision());
        if (v != DecisionValidator.Result.VALID) {
            return new Transition(s, RequestResult.valueOf(v.name()));
        }
        return new Transition(with(s, s.appliedVersionId(), s.declinedOffers(), p, s.templateStateRevision()),
                RequestResult.ACCEPTED_FOR_PROCESSING);
    }

    public EngagementBaseline onApplied(EngagementBaseline s, DecisionApplied e) {
        boolean resolvesPending = s.pendingDecision() != null && s.pendingDecision().requestId().equals(e.requestId());
        PendingDecision pending = resolvesPending ? null : s.pendingDecision();
        if (e.templateStateRevision() <= s.templateStateRevision()) {
            // Late or duplicate: a newer snapshot already holds the state. It still settles its own request.
            return resolvesPending ? with(s, s.appliedVersionId(), s.declinedOffers(), null, s.templateStateRevision()) : s;
        }
        return with(s, e.appliedVersionIdAfter(), e.declinedOffersAfter(), pending, e.templateStateRevision());
    }

    public EngagementBaseline onFailed(EngagementBaseline s, DecisionFailed e) {
        if (s.pendingDecision() == null || !s.pendingDecision().requestId().equals(e.requestId())) {
            return s;
        }
        return with(s, s.appliedVersionId(), s.declinedOffers(), null, s.templateStateRevision());
    }

    private static EngagementBaseline with(EngagementBaseline s, String applied, Set<OfferKey> declined,
            PendingDecision pending, long revision) {
        return new EngagementBaseline(s.templateId(), s.market(), applied, declined, pending, revision);
    }
}
