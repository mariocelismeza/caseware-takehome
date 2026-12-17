package com.caseware.updates.fanout;

import com.caseware.updates.fanout.WorkModel.EnqueueResult;
import com.caseware.updates.fanout.WorkModel.Priority;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The publish side of the template-publish fan-out: turns one {@code TemplatePublished} event into
 * bounded, durable work items for the {@link FanOutWorker}, one region at a time.
 *
 * <p>Which engagements need the slow call after a publish of template T in market M? Only those
 * whose baseline the projection does not trust: UNVERIFIED (not loaded yet, template known) or
 * SUSPECT (reconciliation mismatch, revision anomaly, restore). Engagements with a trusted baseline
 * need no per-engagement work at all: "pending" is computed at read time against the registry.
 * Engagements whose template is still unknown cannot be attributed to T; they stay in backfill.
 *
 * <p>Guarantees:
 * <ul>
 *   <li><b>Stable identity:</b> {@code publicationId = templateId@versionId#contentHash}.</li>
 *   <li><b>Bounded:</b> pages of {@code pageSize}; at most {@code maxPages} per run (one Lambda
 *       invocation in production, re-driven by its SQS message until COMPLETED).</li>
 *   <li><b>Restartable:</b> a checkpoint (cursor + counters) is written with a compare-and-set after
 *       each page. A crash re-processes at most one page; enqueue is idempotent, so nothing is lost
 *       or duplicated.</li>
 *   <li><b>Duplicate delivery:</b> a second run of the same event resumes from the shared checkpoint,
 *       or does nothing once COMPLETED.</li>
 *   <li><b>No extra slow work:</b> work identity is (engagement, verification epoch), not the
 *       publication, so N publishes of a template cost one load per untrusted engagement, not N. A
 *       publish only promotes queued backfill items to {@code PUBLISH_REPAIR} priority.</li>
 *   <li><b>Superseded / withdrawn:</b> the run stops; items already enqueued stay valid, because a
 *       verified baseline is useful whichever version is current.</li>
 *   <li><b>Capacity:</b> the planner never calls the downstream; the worker's permits bound that.</li>
 * </ul>
 */
public final class PublishFanOutPlanner {

    /** Contract of the event emitted by the template store's outbox (and forwarded to each region). */
    public record TemplatePublished(
            String templateId, String versionId, String market, String contentHash, long publicationSeq) {
        public TemplatePublished {
            Objects.requireNonNull(templateId);
            Objects.requireNonNull(versionId);
            Objects.requireNonNull(market);
            Objects.requireNonNull(contentHash);
        }

        public String publicationId() {
            return templateId + "@" + versionId + "#" + contentHash;
        }
    }

    /** Source of engagements needing verification: the regional projection's sparse "untrusted" index. */
    public interface AffectedEngagements {
        record Candidate(WorkKey key, long verificationEpoch, long firmOrdinal) {}

        /** @param afterCursor exclusive; null for the first page. Next cursor is null on the last page. */
        record Page(List<Candidate> candidates, String nextCursor) {}

        Page untrustedBaselines(String templateId, String market, String afterCursor, int limit);
    }

    /** Read access to the (replicated) version registry. */
    public interface PublicationStatus {
        boolean isWithdrawn(String templateId, String versionId);

        long latestPublicationSeq(String templateId, String market);
    }

    public enum State { IN_PROGRESS, COMPLETED, SUPERSEDED, WITHDRAWN }

    public record Progress(
            String publicationId, State state, String cursor, long pagesDone,
            long created, long promoted, long unchanged, long version) {

        Progress next(State s, String c, long newCreated, long newPromoted, long newUnchanged) {
            return new Progress(publicationId, s, c, pagesDone + 1, created + newCreated,
                    promoted + newPromoted, unchanged + newUnchanged, version + 1);
        }

        Progress terminal(State s) {
            return new Progress(publicationId, s, cursor, pagesDone, created, promoted, unchanged, version + 1);
        }
    }

    /** Durable checkpoint per publication (DynamoDB item {@code PUB#id}, condition on version). */
    public interface ProgressStore {
        Optional<Progress> get(String publicationId);

        boolean putIfAbsent(Progress initial);

        boolean replace(Progress expected, Progress next);
    }

    private final WorkStore workStore;
    private final AffectedEngagements source;
    private final PublicationStatus registry;
    private final ProgressStore progress;
    private final Clock clock;
    private final int pageSize;

    public PublishFanOutPlanner(WorkStore workStore, AffectedEngagements source, PublicationStatus registry,
            ProgressStore progress, Clock clock, int pageSize) {
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1");
        }
        this.workStore = workStore;
        this.source = source;
        this.registry = registry;
        this.progress = progress;
        this.clock = clock;
        this.pageSize = pageSize;
    }

    /** Processes up to {@code maxPages} pages and returns the durable progress afterwards. */
    public Progress run(TemplatePublished event, int maxPages) {
        String id = event.publicationId();
        progress.putIfAbsent(new Progress(id, State.IN_PROGRESS, null, 0, 0, 0, 0, 0));
        Progress p = progress.get(id).orElseThrow();
        int pages = 0;
        while (p.state() == State.IN_PROGRESS && pages < maxPages) {
            Optional<State> stop = stopReason(event);
            if (stop.isPresent()) {
                Progress stopped = p.terminal(stop.get());
                p = progress.replace(p, stopped) ? stopped : progress.get(id).orElseThrow();
                continue;
            }
            AffectedEngagements.Page page = source.untrustedBaselines(
                    event.templateId(), event.market(), p.cursor(), pageSize);
            long created = 0;
            long promoted = 0;
            long unchanged = 0;
            for (AffectedEngagements.Candidate c : page.candidates()) {
                EnqueueResult r = workStore.enqueue(new WorkRequest(
                        c.key(), c.verificationEpoch(), Priority.PUBLISH_REPAIR, c.firmOrdinal()), clock.instant());
                switch (r) {
                    case CREATED, GENERATION_ADVANCED -> created++;
                    case PRIORITY_PROMOTED -> promoted++;
                    case IGNORED_DUPLICATE_OR_STALE -> unchanged++;
                }
            }
            State nextState = page.nextCursor() == null ? State.COMPLETED : State.IN_PROGRESS;
            Progress next = p.next(nextState, page.nextCursor(), created, promoted, unchanged);
            // CAS: if another delivery of the same event checkpointed first, continue from its state.
            p = progress.replace(p, next) ? next : progress.get(id).orElseThrow();
            pages++;
        }
        return p;
    }

    private Optional<State> stopReason(TemplatePublished e) {
        if (registry.isWithdrawn(e.templateId(), e.versionId())) {
            return Optional.of(State.WITHDRAWN);
        }
        if (registry.latestPublicationSeq(e.templateId(), e.market()) > e.publicationSeq()) {
            return Optional.of(State.SUPERSEDED);
        }
        return Optional.empty();
    }

    /** In-memory checkpoint store (the fake; production is a conditional DynamoDB write). */
    public static final class InMemoryProgressStore implements ProgressStore {
        private final Map<String, Progress> byId = new HashMap<>();

        @Override
        public synchronized Optional<Progress> get(String publicationId) {
            return Optional.ofNullable(byId.get(publicationId));
        }

        @Override
        public synchronized boolean putIfAbsent(Progress initial) {
            return byId.putIfAbsent(initial.publicationId(), initial) == null;
        }

        @Override
        public synchronized boolean replace(Progress expected, Progress next) {
            Progress cur = byId.get(expected.publicationId());
            if (cur == null || cur.version() != expected.version()) {
                return false;
            }
            byId.put(next.publicationId(), next);
            return true;
        }
    }
}
