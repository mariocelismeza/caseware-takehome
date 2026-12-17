package com.caseware.updates.lifecycle;

import com.caseware.updates.lifecycle.VersionRegistry.TemplateVersion;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Pure decision logic for "what, if anything, is pending for this engagement". Evaluated at read
 * time from the regional projection plus the replicated version registry, so a publish or a
 * withdrawal is visible as soon as the registry replica has it: no per-engagement work is needed.
 *
 * <p>Rules:
 * <ol>
 *   <li>Unknown baseline: say so. Never report "up to date" for an unverified engagement.</li>
 *   <li>Branch: only versions of the engagement's own market that descend from its baseline.</li>
 *   <li>Accumulation: offer one update, to the newest eligible version (net change baseline to
 *       target), not one offer per intermediate version.</li>
 *   <li>Withdrawal: withdrawn versions are never targets. If the applied version itself was
 *       withdrawn, flag it (no automatic rollback) and re-anchor at its nearest live ancestor so a
 *       corrective version published later is still offered.</li>
 *   <li>Decline pins exactly (baseline, target, target content hash). A later target is a different
 *       offer even if it contains the declined changes; the UI is told which declined versions it
 *       includes.</li>
 * </ol>
 */
public final class UpdateEligibility {

    /** The exact offer a user sees and decides on. */
    public record OfferKey(String baselineVersionId, String targetVersionId, String targetContentHash) {
        public OfferKey {
            Objects.requireNonNull(baselineVersionId);
            Objects.requireNonNull(targetVersionId);
            Objects.requireNonNull(targetContentHash);
        }
    }

    /**
     * Projection state of one engagement. {@code appliedVersionId == null} means the baseline has not
     * been verified yet (not backfilled). The creation version is deliberately absent: it is not
     * evidence of the current applied version.
     */
    public record EngagementBaseline(
            String templateId,
            String market,
            String appliedVersionId,
            Set<OfferKey> declinedOffers,
            PendingDecision pendingDecision,
            long templateStateRevision) {
        public EngagementBaseline {
            declinedOffers = declinedOffers == null ? Set.of() : Set.copyOf(declinedOffers);
        }

        public EngagementBaseline(String templateId, String market, String appliedVersionId, Set<OfferKey> declined) {
            this(templateId, market, appliedVersionId, declined, null, 0);
        }

        public static EngagementBaseline unverified(String templateId) {
            return new EngagementBaseline(templateId, null, null, Set.of());
        }
    }

    /**
     * A user's decision that engagement management has accepted for processing but not yet confirmed.
     * It never moves the applied baseline; only a confirmed {@code DecisionApplied} event does.
     */
    public record PendingDecision(
            String requestId, OfferKey offer, DecisionValidator.Decision decision, String requestedBy,
            java.time.Instant requestedAt) {}

    public sealed interface UpdateStatus {}

    /** "Applying update v4 -> v7 (requested by Ana at 10:02)". The baseline is unchanged until confirmed. */
    public record DecisionInProgress(PendingDecision pending) implements UpdateStatus {}

    /** Baseline not verified yet, or inconsistent with the registry. */
    public record Unknown(String reason) implements UpdateStatus {}

    public record UpToDate(boolean appliedVersionWithdrawn) implements UpdateStatus {}

    /** The newest eligible target was explicitly declined; nothing else to offer until a newer one. */
    public record LatestDeclined(OfferKey declined, boolean appliedVersionWithdrawn) implements UpdateStatus {}

    /**
     * @param includedVersionIds versions whose changes the net update contains, oldest first
     * @param previouslyDeclinedIncluded included versions this engagement declined from this baseline
     */
    public record Pending(
            OfferKey offer,
            List<String> includedVersionIds,
            Set<String> previouslyDeclinedIncluded,
            boolean appliedVersionWithdrawn) implements UpdateStatus {}

    private final VersionRegistry registry;

    public UpdateEligibility(VersionRegistry registry) {
        this.registry = registry;
    }

    public UpdateStatus evaluate(EngagementBaseline e) {
        if (e.appliedVersionId() == null) {
            return new Unknown("baseline not yet verified");
        }
        Optional<TemplateVersion> found = registry.get(e.templateId(), e.appliedVersionId());
        if (found.isEmpty() || !found.get().templateId().equals(e.templateId())) {
            return new Unknown("applied version not in registry for this template");
        }
        if (e.pendingDecision() != null) {
            return new DecisionInProgress(e.pendingDecision());
        }
        TemplateVersion base = found.get();
        TemplateVersion anchor = liveAnchor(base);

        List<TemplateVersion> candidates = registry.versionsOf(base.templateId()).stream()
                .filter(v -> v.market().equals(base.market()))
                .filter(v -> !v.withdrawn())
                .filter(v -> v.publicationSeq() > base.publicationSeq())
                .filter(v -> registry.isStrictDescendant(v, anchor.versionId()))
                .toList();
        Optional<TemplateVersion> latest = candidates.stream()
                .max(Comparator.comparingLong(TemplateVersion::publicationSeq));

        if (latest.isEmpty()) {
            return new UpToDate(base.withdrawn());
        }
        TemplateVersion target = latest.get();
        Set<String> onTargetLine = registry.pathAfter(target, anchor.versionId()).orElseThrow().stream()
                .map(TemplateVersion::versionId).collect(Collectors.toSet());
        if (!candidates.stream().allMatch(v -> onTargetLine.contains(v.versionId()))) {
            // Two live lines in one market (e.g. v5a and v5b both children of v4). Choosing one could
            // silently drop the other's changes: fail safe and alert the content team.
            return new Unknown("ambiguous: more than one live version line in market " + base.market());
        }
        OfferKey offer = new OfferKey(base.versionId(), target.versionId(), target.contentHash());
        if (e.declinedOffers().contains(offer)) {
            return new LatestDeclined(offer, base.withdrawn());
        }
        List<String> included = registry.pathAfter(target, anchor.versionId()).orElseThrow().stream()
                .filter(v -> v.publicationSeq() > base.publicationSeq())
                .map(TemplateVersion::versionId)
                .toList();
        Set<String> declinedTargets = e.declinedOffers().stream()
                .filter(d -> d.baselineVersionId().equals(base.versionId()))
                .map(OfferKey::targetVersionId)
                .collect(Collectors.toSet());
        Set<String> previouslyDeclined = included.stream()
                .filter(declinedTargets::contains)
                .collect(Collectors.toUnmodifiableSet());
        return new Pending(offer, included, previouslyDeclined, base.withdrawn());
    }

    /** Nearest non-withdrawn ancestor in the same market (or the version itself if live). */
    private TemplateVersion liveAnchor(TemplateVersion v) {
        TemplateVersion cursor = v;
        while (cursor.withdrawn() && cursor.parentVersionId() != null) {
            Optional<TemplateVersion> parent = registry.get(v.templateId(), cursor.parentVersionId());
            if (parent.isEmpty() || !parent.get().market().equals(v.market())) {
                break;
            }
            cursor = parent.get();
        }
        return cursor;
    }
}
