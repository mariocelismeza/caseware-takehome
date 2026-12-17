package com.caseware.updates.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.caseware.updates.lifecycle.DecisionValidator.Decision;
import com.caseware.updates.lifecycle.DecisionValidator.Result;
import com.caseware.updates.lifecycle.UpdateEligibility.EngagementBaseline;
import com.caseware.updates.lifecycle.UpdateEligibility.LatestDeclined;
import com.caseware.updates.lifecycle.UpdateEligibility.OfferKey;
import com.caseware.updates.lifecycle.UpdateEligibility.Pending;
import com.caseware.updates.lifecycle.UpdateEligibility.Unknown;
import com.caseware.updates.lifecycle.UpdateEligibility.UpToDate;
import com.caseware.updates.lifecycle.UpdateEligibility.UpdateStatus;
import com.caseware.updates.lifecycle.VersionRegistry.TemplateVersion;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Version lifecycle semantics. This logic lives in the Update Status API (read path), not in the
 * fan-out worker, so it is tested as pure functions.
 */
class VersionLifecycleTest {

    private static final String TPL = "AUDIT";
    private VersionRegistry registry;
    private UpdateEligibility eligibility;
    private DecisionValidator validator;

    /** CA market chain v1..vN; ids are opaque strings, ordering comes from publicationSeq. */
    private void publishCa(String id, String parent, long seq) {
        registry.put(new TemplateVersion(TPL, id, "CA", parent, "sha256:" + id, seq, false));
    }

    @BeforeEach
    void setUp() {
        registry = new VersionRegistry();
        eligibility = new UpdateEligibility(registry);
        validator = new DecisionValidator(registry);
        publishCa("v1", null, 1);
        publishCa("v2", "v1", 2);
        publishCa("v3", "v2", 3);
        publishCa("v4", "v3", 4);
    }

    private static EngagementBaseline at(String version, OfferKey... declined) {
        return new EngagementBaseline(TPL, "CA", version, Set.of(declined));
    }

    private static OfferKey offer(String from, String to) {
        return new OfferKey(from, to, "sha256:" + to);
    }

    @Test
    @DisplayName("engagement at the newest version has nothing pending")
    void upToDate() {
        assertEquals(new UpToDate(false), eligibility.evaluate(at("v4")));
    }

    @Test
    @DisplayName("an unverified baseline is reported as unknown, never as up to date")
    void unknownBaseline() {
        assertInstanceOf(Unknown.class, eligibility.evaluate(EngagementBaseline.unverified(TPL)));
        assertInstanceOf(Unknown.class, eligibility.evaluate(at("not-in-registry")));
    }

    @Test
    @DisplayName("a new compatible version is offered against the actual applied baseline")
    void newVersionOffered() {
        publishCa("v5", "v4", 5);
        Pending p = (Pending) eligibility.evaluate(at("v4"));
        assertEquals(offer("v4", "v5"), p.offer());
        assertEquals(List.of("v5"), p.includedVersionIds());
    }

    @Test
    @DisplayName("several accumulated updates become one net offer to the newest eligible version")
    void accumulatedUpdates() {
        publishCa("v5", "v4", 5);
        publishCa("v6", "v5", 6);
        publishCa("v7", "v6", 7);
        Pending p = (Pending) eligibility.evaluate(at("v4"));
        assertEquals(offer("v4", "v7"), p.offer(), "summary is diff(v4, v7), not three summaries");
        assertEquals(List.of("v5", "v6", "v7"), p.includedVersionIds());
    }

    @Test
    @DisplayName("declining pins exactly (baseline, target, content hash)")
    void declinePinsExactOffer() {
        publishCa("v5", "v4", 5);
        assertEquals(new LatestDeclined(offer("v4", "v5"), false),
                eligibility.evaluate(at("v4", offer("v4", "v5"))));
        // A decline recorded against different content does not suppress the real offer.
        OfferKey otherContent = new OfferKey("v4", "v5", "sha256:something-else");
        assertInstanceOf(Pending.class, eligibility.evaluate(at("v4", otherContent)));
    }

    @Test
    @DisplayName("declined v5 does not block v7, which contains v5's changes; the UI is told so")
    void declinedV5ThenV7() {
        publishCa("v5", "v4", 5);
        OfferKey declinedV5 = offer("v4", "v5");
        assertInstanceOf(LatestDeclined.class, eligibility.evaluate(at("v4", declinedV5)));

        publishCa("v6", "v5", 6);
        publishCa("v7", "v6", 7);
        Pending p = (Pending) eligibility.evaluate(at("v4", declinedV5));
        assertEquals(offer("v4", "v7"), p.offer());
        assertEquals(Set.of("v5"), p.previouslyDeclinedIncluded());
    }

    @Test
    @DisplayName("a version withdrawn before it was applied is never offered")
    void withdrawnBeforeApplied() {
        publishCa("v5", "v4", 5);
        publishCa("v6", "v5", 6);
        publishCa("v7", "v6", 7);
        registry.withdraw(TPL, "v7");
        assertEquals(offer("v4", "v6"), ((Pending) eligibility.evaluate(at("v4"))).offer());

        registry.withdraw(TPL, "v6").withdraw(TPL, "v5");
        assertEquals(new UpToDate(false), eligibility.evaluate(at("v4")));
    }

    @Test
    @DisplayName("a withdrawn applied version is flagged (no rollback) and a later fix is offered")
    void withdrawnAfterApplied() {
        publishCa("v5", "v4", 5);
        registry.withdraw(TPL, "v5");
        assertEquals(new UpToDate(true), eligibility.evaluate(at("v5")),
                "nothing is rolled back automatically; the user is told the version was withdrawn");

        publishCa("v6", "v4", 6); // corrective version branched from the last good version
        Pending p = (Pending) eligibility.evaluate(at("v5"));
        assertEquals(offer("v5", "v6"), p.offer(), "net diff v5 -> v6 shows the withdrawn changes being reversed");
        assertTrue(p.appliedVersionWithdrawn());
    }

    @Test
    @DisplayName("declined v5 from baseline v3, then v7 (containing v5) is offered as v3 -> v7")
    void declinedFromV3ThenV7() {
        publishCa("v5", "v4", 5);
        OfferKey declined = offer("v3", "v5");
        publishCa("v6", "v5", 6);
        publishCa("v7", "v6", 7);
        Pending p = (Pending) eligibility.evaluate(at("v3", declined));
        assertEquals(offer("v3", "v7"), p.offer());
        assertEquals(List.of("v4", "v5", "v6", "v7"), p.includedVersionIds());
        assertEquals(Set.of("v5"), p.previouslyDeclinedIncluded());
    }

    @Test
    @DisplayName("v5 withdrawn after being declined: nothing pending; a later v6 built on v5 is offered and flagged")
    void withdrawnAfterDeclined() {
        publishCa("v5", "v4", 5);
        OfferKey declined = offer("v4", "v5");
        registry.withdraw(TPL, "v5");
        assertEquals(new UpToDate(false), eligibility.evaluate(at("v4", declined)));

        publishCa("v6", "v5", 6);
        Pending p = (Pending) eligibility.evaluate(at("v4", declined));
        assertEquals(offer("v4", "v6"), p.offer());
        assertEquals(List.of("v5", "v6"), p.includedVersionIds());
        assertEquals(Set.of("v5"), p.previouslyDeclinedIncluded());
    }

    @Test
    @DisplayName("two live lines in one market (non-linear branch) fail safe instead of guessing")
    void sameMarketForkIsAmbiguous() {
        publishCa("v5a", "v4", 5);
        publishCa("v5b", "v4", 6);
        UpdateStatus s = eligibility.evaluate(at("v4"));
        assertInstanceOf(Unknown.class, s);
        registry.withdraw(TPL, "v5a"); // content team resolves the fork
        assertEquals(offer("v4", "v5b"), ((Pending) eligibility.evaluate(at("v4"))).offer());
    }

    @Test
    @DisplayName("market branches: only same-market descendants are eligible")
    void crossMarketBranches() {
        registry.put(new TemplateVersion(TPL, "eu-1", "EU", "v3", "sha256:eu-1", 10, false));
        registry.put(new TemplateVersion(TPL, "eu-2", "EU", "eu-1", "sha256:eu-2", 11, false));
        publishCa("v5", "v4", 12);

        assertEquals(offer("v3", "v5"), ((Pending) eligibility.evaluate(at("v3"))).offer());
        Pending eu = (Pending) eligibility.evaluate(new EngagementBaseline(TPL, "EU", "eu-1", Set.of()));
        assertEquals(new OfferKey("eu-1", "eu-2", "sha256:eu-2"), eu.offer());
    }

    @Test
    @DisplayName("version ids are opaque: ordering uses the publication sequence, not the id")
    void opaqueVersionIds() {
        publishCa("2026.10", "v4", 5);
        publishCa("2026.9-hotfix", "2026.10", 6);
        assertEquals(offer("v4", "2026.9-hotfix"), ((Pending) eligibility.evaluate(at("v4"))).offer());
    }

    @Test
    @DisplayName("two products sharing version ids never cross: lookups, withdrawals and offers are per template")
    void versionIdentityIsPerProduct() {
        String other = "REVIEW";
        registry.put(new TemplateVersion(other, "v4", "CA", null, "sha256:review-v4", 20, false));
        registry.put(new TemplateVersion(other, "v5", "CA", "v4", "sha256:review-v5", 21, false));

        assertEquals(new UpToDate(false), eligibility.evaluate(at("v4")), "REVIEW's v5 is not AUDIT's update");
        Pending review = assertInstanceOf(Pending.class,
                eligibility.evaluate(new EngagementBaseline(other, "CA", "v4", Set.of())),
                "REVIEW's own v5 must be offered to a REVIEW engagement");
        assertEquals(new OfferKey("v4", "v5", "sha256:review-v5"), review.offer());

        registry.withdraw(other, "v4");
        assertEquals(false, registry.get(TPL, "v4").orElseThrow().withdrawn(), "withdrawal is scoped to REVIEW");
        assertEquals(Result.TARGET_NOT_ELIGIBLE,
                validator.validate(TPL, "v4", new OfferKey("v4", "v5", "sha256:review-v5"), Decision.ACCEPT));

        publishCa("v5", "v4", 22);
        assertEquals(Result.TARGET_CONTENT_MISMATCH,
                validator.validate(TPL, "v4", new OfferKey("v4", "v5", "sha256:review-v5"), Decision.ACCEPT));
        assertEquals(Result.VALID, validator.validate(TPL, "v4", offer("v4", "v5"), Decision.ACCEPT));
    }

    @Test
    @DisplayName("versions are immutable: re-publishing a key with different content is refused")
    void republishWithDifferentContentRefused() {
        registry.put(new TemplateVersion(TPL, "v4", "CA", "v3", "sha256:v4", 4, false)); // duplicate event: no-op
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> registry.put(new TemplateVersion(TPL, "v4", "CA", "v3", "sha256:changed", 4, false)));
    }

    @Test
    @DisplayName("a regional cache refreshed by registryRevision sees withdrawals; a publicationSeq watermark would not")
    void withdrawalReachesIncrementalCache() {
        VersionRegistry replica = new VersionRegistry().applyReplicated(registry.changesSince(0));
        UpdateEligibility regional = new UpdateEligibility(replica);
        publishCa("v5", "v4", 5);
        long seen = replica.revision();
        replica.applyReplicated(registry.changesSince(seen));
        assertEquals(offer("v4", "v5"), ((Pending) regional.evaluate(at("v4"))).offer());

        long maxSeqSeen = 5;
        long revisionSeen = replica.revision();
        registry.withdraw(TPL, "v5");

        assertTrue(registry.all().stream().noneMatch(v -> v.publicationSeq() > maxSeqSeen),
                "refresh by publicationSeq would miss the withdrawal");
        List<TemplateVersion> changes = registry.changesSince(revisionSeen);
        assertEquals(1, changes.size());
        assertTrue(changes.get(0).withdrawn());

        replica.applyReplicated(changes);
        assertEquals(new UpToDate(false), regional.evaluate(at("v4")));
    }

    @Test
    @DisplayName("H01: a withdrawal that arrives before its publish is kept (tombstone) and replicated")
    void withdrawBeforePublishIsPreserved() {
        registry.withdraw(TPL, "v5");
        publishCa("v5", "v4", 5);
        assertTrue(registry.get(TPL, "v5").orElseThrow().withdrawn());
        assertEquals(new UpToDate(false), eligibility.evaluate(at("v4")));
        assertTrue(registry.changesSince(4).get(0).withdrawn(), "replicas receive it already withdrawn");
    }

    @Test
    @DisplayName("H02: revision 2 replicated before revision 1: checkpoint waits, the next fetch recovers revision 1")
    void replicaRecoversOutOfOrderRevision() {
        VersionRegistry replica = new VersionRegistry().applyReplicated(registry.changesSince(0)); // revisions 1..4
        publishCa("v5", "v4", 5);   // revision 5
        publishCa("v6", "v5", 6);   // revision 6
        List<TemplateVersion> pending = registry.changesSince(replica.revision());

        replica.applyReplicated(List.of(pending.get(1)));                // revision 6 arrives first
        assertEquals(4, replica.revision(), "checkpoint does not jump over the missing revision 5");
        assertTrue(replica.hasGap());
        assertTrue(replica.get(TPL, "v5").isEmpty());

        replica.applyReplicated(registry.changesSince(replica.revision())); // re-reads 5 (and 6, idempotent)
        assertTrue(replica.get(TPL, "v5").isPresent());
        assertEquals(6, replica.revision());
        assertEquals(false, replica.hasGap());
        assertEquals(offer("v4", "v6"), ((Pending) new UpdateEligibility(replica).evaluate(at("v4"))).offer());
    }

    @Test
    @DisplayName("H02 backstop: a replication record that never arrives is repaired by a full reload")
    void lostRecordRepairedByReload() {
        VersionRegistry replica = new VersionRegistry().applyReplicated(registry.changesSince(0));
        publishCa("v5", "v4", 5);
        publishCa("v6", "v5", 6);
        replica.applyReplicated(List.of(registry.changesSince(4).get(1))); // revision 5 is lost
        assertTrue(replica.hasGap());

        replica.reloadFrom(registry);
        assertEquals(false, replica.hasGap());
        assertEquals(6, replica.revision());
        assertTrue(replica.get(TPL, "v5").isPresent());
    }

    @Nested
    class Decisions {

        @BeforeEach
        void publishMore() {
            publishCa("v5", "v4", 5);
            publishCa("v6", "v5", 6);
        }

        @Test
        @DisplayName("accepting the offer that was shown is valid")
        void validAccept() {
            assertEquals(Result.VALID, validator.validate(TPL, "v4", offer("v4", "v6"), Decision.ACCEPT));
        }

        @Test
        @DisplayName("concurrent decision: the baseline moved, the second decision is rejected")
        void staleBaseline() {
            assertEquals(Result.STALE_BASELINE, validator.validate(TPL, "v6", offer("v4", "v6"), Decision.ACCEPT));
        }

        @Test
        @DisplayName("withdrawal between display and click blocks accept but not decline")
        void withdrawnBetweenDisplayAndClick() {
            registry.withdraw(TPL, "v6");
            assertEquals(Result.TARGET_WITHDRAWN, validator.validate(TPL, "v4", offer("v4", "v6"), Decision.ACCEPT));
            assertEquals(Result.VALID, validator.validate(TPL, "v4", offer("v4", "v6"), Decision.DECLINE));
        }

        @Test
        @DisplayName("the decision must reference the exact content that was summarised")
        void contentMismatch() {
            assertEquals(Result.TARGET_CONTENT_MISMATCH,
                    validator.validate(TPL, "v4", new OfferKey("v4", "v6", "sha256:stale"), Decision.ACCEPT));
        }

        @Test
        @DisplayName("cross-market target is not eligible")
        void crossMarketTarget() {
            registry.put(new TemplateVersion(TPL, "eu-1", "EU", "v3", "sha256:eu-1", 10, false));
            assertEquals(Result.TARGET_NOT_ELIGIBLE,
                    validator.validate(TPL, "v4", new OfferKey("v4", "eu-1", "sha256:eu-1"), Decision.ACCEPT));
        }

        @Test
        @DisplayName("publish racing a decision: the shown offer stays valid, the newer one is offered next")
        void publishRacesDecision() {
            OfferKey shown = offer("v4", "v6");
            publishCa("v7", "v6", 7); // published while the user was reading the v4 -> v6 summary
            assertEquals(Result.VALID, validator.validate(TPL, "v4", shown, Decision.DECLINE));

            UpdateStatus next = eligibility.evaluate(at("v4", shown));
            Pending p = (Pending) next;
            assertEquals(offer("v4", "v7"), p.offer());
            assertEquals(Set.of("v6"), p.previouslyDeclinedIncluded());
        }
    }
}
