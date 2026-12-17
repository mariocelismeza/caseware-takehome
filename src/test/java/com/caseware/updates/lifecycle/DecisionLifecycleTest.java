package com.caseware.updates.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.caseware.updates.lifecycle.DecisionTransitions.DecisionApplied;
import com.caseware.updates.lifecycle.DecisionTransitions.DecisionFailed;
import com.caseware.updates.lifecycle.DecisionTransitions.RequestResult;
import com.caseware.updates.lifecycle.DecisionTransitions.Transition;
import com.caseware.updates.lifecycle.DecisionValidator.Decision;
import com.caseware.updates.lifecycle.UpdateEligibility.DecisionInProgress;
import com.caseware.updates.lifecycle.UpdateEligibility.EngagementBaseline;
import com.caseware.updates.lifecycle.UpdateEligibility.LatestDeclined;
import com.caseware.updates.lifecycle.UpdateEligibility.OfferKey;
import com.caseware.updates.lifecycle.UpdateEligibility.Pending;
import com.caseware.updates.lifecycle.UpdateEligibility.PendingDecision;
import com.caseware.updates.lifecycle.UpdateEligibility.UpToDate;
import com.caseware.updates.lifecycle.VersionRegistry.TemplateVersion;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Intent versus confirmed application of a user decision, as seen by the projection and the UI. */
class DecisionLifecycleTest {

    private static final String TPL = "AUDIT";
    private static final Instant NOW = Instant.parse("2026-03-02T10:02:00Z");

    private VersionRegistry registry;
    private UpdateEligibility eligibility;
    private DecisionTransitions transitions;
    private EngagementBaseline atV4;

    private void publish(String id, String parent, long seq) {
        registry.put(new TemplateVersion(TPL, id, "CA", parent, "sha256:" + id, seq, false));
    }

    private static OfferKey offer(String from, String to) {
        return new OfferKey(from, to, "sha256:" + to);
    }

    private static PendingDecision decide(String requestId, OfferKey offer, Decision d, String user) {
        return new PendingDecision(requestId, offer, d, user, NOW);
    }

    /** Snapshot event as engagement management emits it after applying an accept. */
    private static DecisionApplied accepted(String requestId, OfferKey offer, long revision) {
        return new DecisionApplied(requestId, Decision.ACCEPT, offer, offer.targetVersionId(), Set.of(), revision);
    }

    private static DecisionApplied declined(String requestId, OfferKey offer, long revision) {
        return new DecisionApplied(requestId, Decision.DECLINE, offer, offer.baselineVersionId(), Set.of(offer), revision);
    }

    @BeforeEach
    void setUp() {
        registry = new VersionRegistry();
        eligibility = new UpdateEligibility(registry);
        transitions = new DecisionTransitions(new DecisionValidator(registry));
        publish("v4", null, 4);
        publish("v5", "v4", 5);
        publish("v6", "v5", 6);
        atV4 = new EngagementBaseline(TPL, "CA", "v4", Set.of(), null, 10);
    }

    @Test
    @DisplayName("accepting records intent only: the baseline does not move and the UI shows 'applying'")
    void intentDoesNotAdvanceBaseline() {
        Transition t = transitions.request(atV4, decide("r1", offer("v4", "v6"), Decision.ACCEPT, "ana"));
        assertEquals(RequestResult.ACCEPTED_FOR_PROCESSING, t.result());
        assertEquals("v4", t.state().appliedVersionId());
        assertInstanceOf(DecisionInProgress.class, eligibility.evaluate(t.state()));
    }

    @Test
    @DisplayName("confirmed application advances the baseline and clears the pending decision")
    void confirmationAdvancesBaseline() {
        EngagementBaseline pending = transitions.request(atV4,
                decide("r1", offer("v4", "v6"), Decision.ACCEPT, "ana")).state();
        EngagementBaseline applied = transitions.onApplied(pending,
                accepted("r1", offer("v4", "v6"), 11));
        assertEquals("v6", applied.appliedVersionId());
        assertNull(applied.pendingDecision());
        assertEquals(new UpToDate(false), eligibility.evaluate(applied));
    }

    @Test
    @DisplayName("failed application keeps the baseline and the same offer comes back")
    void failureKeepsBaseline() {
        EngagementBaseline pending = transitions.request(atV4,
                decide("r1", offer("v4", "v6"), Decision.ACCEPT, "ana")).state();
        EngagementBaseline failed = transitions.onFailed(pending, new DecisionFailed("r1", "apply timed out"));
        assertEquals("v4", failed.appliedVersionId());
        assertEquals(offer("v4", "v6"), ((Pending) eligibility.evaluate(failed)).offer());
    }

    @Test
    @DisplayName("same offer, two users: the second is told a decision is in progress; a retry is idempotent")
    void concurrentUsersOnSameOffer() {
        EngagementBaseline pending = transitions.request(atV4,
                decide("r1", offer("v4", "v6"), Decision.ACCEPT, "ana")).state();
        assertEquals(RequestResult.DECISION_IN_PROGRESS, transitions.request(pending,
                decide("r2", offer("v4", "v6"), Decision.DECLINE, "ben")).result());
        assertEquals(RequestResult.DUPLICATE_REQUEST, transitions.request(pending,
                decide("r1", offer("v4", "v6"), Decision.ACCEPT, "ana")).result());

        EngagementBaseline applied = transitions.onApplied(pending,
                accepted("r1", offer("v4", "v6"), 11));
        assertEquals(RequestResult.STALE_BASELINE, transitions.request(applied,
                decide("r2", offer("v4", "v6"), Decision.DECLINE, "ben")).result(),
                "ben's offer was for v4, which is no longer the baseline");
    }

    @Test
    @DisplayName("duplicate and late confirmations are ignored by revision")
    void duplicateAndLateEvents() {
        EngagementBaseline applied = transitions.onApplied(atV4,
                accepted("r1", offer("v4", "v5"), 11));
        assertSame(applied, transitions.onApplied(applied,
                accepted("r1", offer("v4", "v5"), 11)));
        EngagementBaseline later = transitions.onApplied(applied,
                accepted("r2", offer("v5", "v6"), 12));
        assertSame(later, transitions.onApplied(later,
                accepted("r1", offer("v4", "v5"), 11)), "late event cannot roll back");
        assertEquals("v6", later.appliedVersionId());
    }

    @Test
    @DisplayName("a confirmed decline pins the offer; a newer version is offered afterwards")
    void confirmedDecline() {
        EngagementBaseline declined = transitions.onApplied(atV4,
                declined("r1", offer("v4", "v6"), 11));
        assertInstanceOf(LatestDeclined.class, eligibility.evaluate(declined));
        publish("v7", "v6", 7);
        Pending p = (Pending) eligibility.evaluate(declined);
        assertEquals(offer("v4", "v7"), p.offer());
        assertEquals(Set.of("v6"), p.previouslyDeclinedIncluded());
    }

    @Test
    @DisplayName("a stale decision after a newer publish applies what the user saw, then offers the newer one")
    void staleDecisionAfterNewerPublication() {
        OfferKey shown = offer("v4", "v6");
        publish("v7", "v6", 7);
        Transition t = transitions.request(atV4, decide("r1", shown, Decision.ACCEPT, "ana"));
        assertEquals(RequestResult.ACCEPTED_FOR_PROCESSING, t.result());
        EngagementBaseline applied = transitions.onApplied(t.state(),
                accepted("r1", shown, 11));
        assertEquals(offer("v6", "v7"), ((Pending) eligibility.evaluate(applied)).offer());
    }

    @Test
    @DisplayName("withdrawal between display and click rejects the accept before it reaches engagement management")
    void withdrawnBeforeClick() {
        registry.withdraw(TPL, "v6");
        assertEquals(RequestResult.TARGET_WITHDRAWN, transitions.request(atV4,
                decide("r1", offer("v4", "v6"), Decision.ACCEPT, "ana")).result());
    }

    @Test
    @DisplayName("out of order: DECLINE v7 (rev 11) arrives before ACCEPT v5 (rev 10); baseline is still v5")
    void outOfOrderAcceptThenDecline() {
        publish("v7", "v6", 7);
        OfferKey acceptV5 = offer("v4", "v5");
        OfferKey declineV7 = offer("v5", "v7");
        EngagementBaseline pending = transitions.request(atV4, decide("r10", acceptV5, Decision.ACCEPT, "ana")).state();

        // Revision 11 first: its snapshot already says applied = v5, declined = {v5 -> v7}.
        EngagementBaseline afterRev11 = transitions.onApplied(pending,
                new DecisionApplied("r11", Decision.DECLINE, declineV7, "v5", Set.of(declineV7), 11));
        EngagementBaseline afterRev10 = transitions.onApplied(afterRev11,
                new DecisionApplied("r10", Decision.ACCEPT, acceptV5, "v5", Set.of(), 10));

        assertEquals("v5", afterRev10.appliedVersionId());
        assertEquals(Set.of(declineV7), afterRev10.declinedOffers());
        assertEquals(11, afterRev10.templateStateRevision());
        assertNull(afterRev10.pendingDecision(), "the late event still settles its own pending request");
        assertInstanceOf(LatestDeclined.class, eligibility.evaluate(afterRev10));
    }

    @Test
    @DisplayName("a late failure for an already-settled request changes nothing")
    void lateFailureIgnored() {
        EngagementBaseline applied = transitions.onApplied(
                transitions.request(atV4, decide("r1", offer("v4", "v6"), Decision.ACCEPT, "ana")).state(),
                accepted("r1", offer("v4", "v6"), 11));
        assertSame(applied, transitions.onFailed(applied, new DecisionFailed("r1", "late timeout report")));
        assertEquals("v6", applied.appliedVersionId());
    }
}
