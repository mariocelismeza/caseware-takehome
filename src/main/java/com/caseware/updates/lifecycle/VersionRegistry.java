package com.caseware.updates.lifecycle;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Read model of published template versions (non-confidential, replicated to every region).
 *
 * <p>Identity is {@code (templateId, versionId)}: version ids are only unique within a product, so
 * every lookup, parent traversal and withdrawal is scoped to one template.
 *
 * <p>Two orderings, deliberately separate:
 * <ul>
 *   <li>{@code publicationSeq}: immutable order of publication, used for "newest eligible";</li>
 *   <li>{@code registryRevision}: dense order of registry <em>mutations</em> (publish and withdraw),
 *       used by caches to refresh incrementally. A withdrawal keeps its {@code publicationSeq} but gets
 *       a new {@code registryRevision}, so a cache that refreshed by {@code publicationSeq} would never
 *       see it.</li>
 * </ul>
 *
 * <p>Replication is per item and unordered, so a replica can receive revision 2 before revision 1.
 * Its watermark is therefore a contiguous checkpoint, not the highest revision seen.
 */
public final class VersionRegistry {

    public record VersionKey(String templateId, String versionId) {
        public VersionKey {
            Objects.requireNonNull(templateId);
            Objects.requireNonNull(versionId);
        }
    }

    /**
     * @param publicationSeq monotonically increasing sequence assigned by the template store's outbox
     * @param contentHash SHA-256 of the canonicalised template content (immutable per version)
     * @param registryRevision revision of the last registry mutation of this entry (assigned by the registry)
     */
    public record TemplateVersion(
            String templateId,
            String versionId,
            String market,
            String parentVersionId,
            String contentHash,
            long publicationSeq,
            boolean withdrawn,
            long registryRevision) {
        public TemplateVersion {
            Objects.requireNonNull(templateId);
            Objects.requireNonNull(versionId);
            Objects.requireNonNull(market);
            Objects.requireNonNull(contentHash);
        }

        /** As published by the template store; the registry assigns {@code registryRevision}. */
        public TemplateVersion(String templateId, String versionId, String market, String parentVersionId,
                String contentHash, long publicationSeq, boolean withdrawn) {
            this(templateId, versionId, market, parentVersionId, contentHash, publicationSeq, withdrawn, 0);
        }

        public VersionKey key() {
            return new VersionKey(templateId, versionId);
        }

        TemplateVersion withRevision(long revision, boolean isWithdrawn) {
            return new TemplateVersion(templateId, versionId, market, parentVersionId, contentHash,
                    publicationSeq, isWithdrawn, revision);
        }
    }

    private final Map<VersionKey, TemplateVersion> byKey = new HashMap<>();
    /** Withdrawals that arrived before the version's publish event (home side). */
    private final Set<VersionKey> tombstones = new HashSet<>();
    /** Home side: one entry per mutation, dense revisions 1..n. Replicated as-is. */
    private final List<TemplateVersion> changeLog = new ArrayList<>();
    /** Highest revision r such that every revision 1..r has been applied (the safe refresh watermark). */
    private long checkpoint;
    /** Revisions applied out of order, above the checkpoint, waiting for the gap below them to fill. */
    private final SortedSet<Long> aheadOfCheckpoint = new TreeSet<>();
    private long nextRevision;

    /** Publishes a version. Idempotent for the same content; a different hash for the same key is refused. */
    public VersionRegistry put(TemplateVersion v) {
        TemplateVersion existing = byKey.get(v.key());
        if (existing != null) {
            if (!existing.contentHash().equals(v.contentHash())) {
                throw new IllegalStateException("versions are immutable: " + v.key() + " already has other content");
            }
            return this; // duplicate publish event
        }
        // A withdrawal that overtook its publish (separate events, no ordering guarantee) is kept as a tombstone.
        boolean withdrawn = v.withdrawn() || tombstones.remove(v.key());
        record(v.withRevision(++nextRevision, withdrawn));
        return this;
    }

    public VersionRegistry withdraw(String templateId, String versionId) {
        VersionKey key = new VersionKey(templateId, versionId);
        TemplateVersion cur = byKey.get(key);
        if (cur == null) {
            tombstones.add(key); // applied when the publish arrives; no visible change, so no revision
        } else if (!cur.withdrawn()) {
            record(cur.withRevision(++nextRevision, true));
        }
        return this;
    }

    private void record(TemplateVersion v) {
        byKey.put(v.key(), v);
        changeLog.add(v);
        markApplied(v.registryRevision());
    }

    /**
     * Replica side: applies change-log entries in any order (per-key revision guard), but advances the
     * checkpoint only through a gap-free prefix, so the next {@link #changesSince(long)} re-reads the gap.
     */
    public VersionRegistry applyReplicated(List<TemplateVersion> changes) {
        for (TemplateVersion v : changes) {
            TemplateVersion cur = byKey.get(v.key());
            if (cur == null || v.registryRevision() > cur.registryRevision()) {
                byKey.put(v.key(), v);
            }
            markApplied(v.registryRevision());
        }
        return this;
    }

    /** Backstop for a gap that never fills (e.g. a lost replication record): replace state from a snapshot. */
    public VersionRegistry reloadFrom(VersionRegistry source) {
        byKey.clear();
        aheadOfCheckpoint.clear();
        source.byKey.values().forEach(v -> byKey.put(v.key(), v));
        checkpoint = source.checkpoint;
        return this;
    }

    private void markApplied(long revision) {
        if (revision > checkpoint) {
            aheadOfCheckpoint.add(revision);
        }
        while (aheadOfCheckpoint.remove(checkpoint + 1)) {
            checkpoint++;
        }
    }

    /** Home side: every mutation after {@code sinceRevision}, in revision order (superseded ones included). */
    public List<TemplateVersion> changesSince(long sinceRevision) {
        return changeLog.stream().filter(v -> v.registryRevision() > sinceRevision).toList();
    }

    /** Safe incremental-refresh watermark: all revisions up to it are applied. */
    public long revision() {
        return checkpoint;
    }

    /** True while some revision above the checkpoint was applied but one below it is still missing. */
    public boolean hasGap() {
        return !aheadOfCheckpoint.isEmpty();
    }

    public Optional<TemplateVersion> get(String templateId, String versionId) {
        return versionId == null ? Optional.empty() : Optional.ofNullable(byKey.get(new VersionKey(templateId, versionId)));
    }

    public List<TemplateVersion> versionsOf(String templateId) {
        return byKey.values().stream().filter(v -> v.templateId().equals(templateId)).toList();
    }

    public Collection<TemplateVersion> all() {
        return byKey.values();
    }

    /** True if {@code ancestorId} (same template) is a strict ancestor of {@code version}. */
    public boolean isStrictDescendant(TemplateVersion version, String ancestorId) {
        return pathAfter(version, ancestorId).filter(p -> !p.isEmpty()).isPresent();
    }

    /**
     * Versions strictly after {@code ancestorId} up to and including {@code version}, oldest first,
     * or empty if {@code ancestorId} is not an ancestor. Traversal never leaves the template.
     */
    public Optional<List<TemplateVersion>> pathAfter(TemplateVersion version, String ancestorId) {
        List<TemplateVersion> reversed = new ArrayList<>();
        TemplateVersion cursor = version;
        int guard = 0;
        while (cursor != null && guard++ < 10_000) {
            if (cursor.versionId().equals(ancestorId)) {
                return Optional.of(reversed.reversed());
            }
            reversed.add(cursor);
            cursor = cursor.parentVersionId() == null ? null
                    : byKey.get(new VersionKey(version.templateId(), cursor.parentVersionId()));
        }
        return Optional.empty();
    }
}
