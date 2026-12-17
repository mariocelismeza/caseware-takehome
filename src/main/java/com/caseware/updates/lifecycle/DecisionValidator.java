package com.caseware.updates.lifecycle;

import com.caseware.updates.lifecycle.UpdateEligibility.OfferKey;
import com.caseware.updates.lifecycle.VersionRegistry.TemplateVersion;
import java.util.Optional;

/**
 * Validates an accept/decline against the exact offer the user saw. A decision is bound to
 * (baseline, target, content hash), never to "whatever is latest now". This is a pre-check in the
 * Update Status API; the authoritative guard is engagement management's compare-and-set
 * "apply target T only if the applied version is still B", because only it owns engagement state.
 */
public final class DecisionValidator {

    public enum Decision { ACCEPT, DECLINE }

    public enum Result {
        VALID,
        /** Applied version changed since the offer was shown (concurrent decision in another tab). */
        STALE_BASELINE,
        /** Target withdrawn after it was shown; user must refresh. Only blocks ACCEPT. */
        TARGET_WITHDRAWN,
        /** Registry content for the target differs from what was summarised and shown. */
        TARGET_CONTENT_MISMATCH,
        /** Target is not a same-market descendant of the baseline. */
        TARGET_NOT_ELIGIBLE
    }

    private final VersionRegistry registry;

    public DecisionValidator(VersionRegistry registry) {
        this.registry = registry;
    }

    public Result validate(String templateId, String currentAppliedVersionId, OfferKey shown, Decision decision) {
        if (!shown.baselineVersionId().equals(currentAppliedVersionId)) {
            return Result.STALE_BASELINE;
        }
        // Both lookups are scoped to the engagement's template: an identical version id in another
        // product is a different version and can never become this engagement's target.
        Optional<TemplateVersion> target = registry.get(templateId, shown.targetVersionId());
        Optional<TemplateVersion> base = registry.get(templateId, shown.baselineVersionId());
        if (target.isEmpty() || base.isEmpty()
                || !target.get().market().equals(base.get().market())
                || target.get().publicationSeq() <= base.get().publicationSeq()
                || !(registry.isStrictDescendant(target.get(), base.get().versionId()) || base.get().withdrawn())) {
            return Result.TARGET_NOT_ELIGIBLE;
        }
        if (!target.get().contentHash().equals(shown.targetContentHash())) {
            return Result.TARGET_CONTENT_MISMATCH;
        }
        if (decision == Decision.ACCEPT && target.get().withdrawn()) {
            return Result.TARGET_WITHDRAWN;
        }
        // A newer version published since the offer was shown does not invalidate it: the user
        // decides on what they saw; the newer version becomes the next offer afterwards.
        return Result.VALID;
    }
}
