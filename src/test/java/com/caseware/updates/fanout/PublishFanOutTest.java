package com.caseware.updates.fanout;

import static com.caseware.updates.fanout.TestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.caseware.updates.fanout.Downstream.EngagementTemplateState;
import com.caseware.updates.fanout.ProjectionSink.InMemoryProjection;
import com.caseware.updates.fanout.ProjectionSink.InMemoryProjection.Trust;
import com.caseware.updates.fanout.PublishFanOutPlanner.AffectedEngagements;
import com.caseware.updates.fanout.PublishFanOutPlanner.InMemoryProgressStore;
import com.caseware.updates.fanout.PublishFanOutPlanner.Progress;
import com.caseware.updates.fanout.PublishFanOutPlanner.PublicationStatus;
import com.caseware.updates.fanout.PublishFanOutPlanner.State;
import com.caseware.updates.fanout.PublishFanOutPlanner.TemplatePublished;
import com.caseware.updates.fanout.TestSupport.FakeClock;
import com.caseware.updates.fanout.TestSupport.FakeDownstream;
import com.caseware.updates.fanout.TestSupport.SimulatedCrash;
import com.caseware.updates.fanout.WorkModel.Priority;
import com.caseware.updates.fanout.WorkModel.Status;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import com.caseware.updates.fanout.WorkModel.WorkerConfig;
import com.caseware.updates.lifecycle.UpdateEligibility;
import com.caseware.updates.lifecycle.UpdateEligibility.EngagementBaseline;
import com.caseware.updates.lifecycle.UpdateEligibility.LatestDeclined;
import com.caseware.updates.lifecycle.UpdateEligibility.OfferKey;
import com.caseware.updates.lifecycle.UpdateEligibility.Pending;
import com.caseware.updates.lifecycle.UpdateEligibility.Unknown;
import com.caseware.updates.lifecycle.UpdateEligibility.UpdateStatus;
import com.caseware.updates.lifecycle.VersionRegistry;
import com.caseware.updates.lifecycle.VersionRegistry.TemplateVersion;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The template-publish fan-out end to end: TemplatePublished event, planner (enumeration,
 * checkpoints, idempotent seeding), worker (bounded slow calls), projection, read-time eligibility.
 */
class PublishFanOutTest {

    private static final String TPL = "AUDIT";
    private static final WorkKey TRUSTED = new WorkKey("firm-a", "eng-trusted");
    private static final WorkKey SUSPECT = new WorkKey("firm-a", "eng-suspect");
    private static final WorkKey UNVERIFIED_KNOWN = new WorkKey("firm-b", "eng-unverified");
    private static final WorkKey UNKNOWN_TEMPLATE = new WorkKey("firm-b", "eng-unknown-template");
    private static final WorkKey OTHER_TEMPLATE = new WorkKey("firm-c", "eng-other");

    private FakeClock clock;
    private InMemoryWorkStore store;
    private InMemoryProjection projection;
    private VersionRegistry registry;
    private InMemoryProgressStore progress;
    private FakeDownstream downstream;

    private static EngagementTemplateState at(WorkKey k, String version, long rev) {
        return new EngagementTemplateState(k, TPL, "CA", version, "sha256:" + version, rev, T0);
    }

    private void publish(String id, String parent, long seq) {
        registry.put(new TemplateVersion(TPL, id, "CA", parent, "sha256:" + id, seq, false));
    }

    private static TemplatePublished event(String version, long seq) {
        return new TemplatePublished(TPL, version, "CA", "sha256:" + version, seq);
    }

    private final PublicationStatus registryStatus = new PublicationStatus() {
        @Override
        public boolean isWithdrawn(String templateId, String versionId) {
            return registry.get(templateId, versionId).map(TemplateVersion::withdrawn).orElse(false);
        }

        @Override
        public long latestPublicationSeq(String templateId, String market) {
            return registry.all().stream()
                    .filter(v -> v.templateId().equals(templateId) && v.market().equals(market) && !v.withdrawn())
                    .mapToLong(TemplateVersion::publicationSeq).max().orElse(0);
        }
    };

    @BeforeEach
    void setUp() {
        clock = new FakeClock(T0);
        store = new InMemoryWorkStore(5);
        projection = new InMemoryProjection();
        registry = new VersionRegistry();
        progress = new InMemoryProgressStore();
        downstream = new FakeDownstream();
        publish("v4", null, 4);

        projection.applyEvent(at(TRUSTED, "v4", 1));            // created via instrumented path
        projection.applyEvent(at(SUSPECT, "v4", 2));
        projection.markSuspect(SUSPECT);                         // reconciliation mismatch
        projection.seedUnverified(UNVERIFIED_KNOWN, TPL, 0);     // backfill seed, template known
        projection.seedUnverified(UNKNOWN_TEMPLATE, null, 0);    // backfill seed, template unknown
        projection.seedUnverified(OTHER_TEMPLATE, "OTHER", 0);
        store.enqueue(new WorkRequest(UNVERIFIED_KNOWN, 0, Priority.BACKFILL, 3), T0);
        store.enqueue(new WorkRequest(UNKNOWN_TEMPLATE, 0, Priority.BACKFILL, 0), T0);
    }

    private PublishFanOutPlanner planner(WorkStore s, AffectedEngagements src, int pageSize) {
        return new PublishFanOutPlanner(s, src, registryStatus, progress, clock, pageSize);
    }

    private FanOutWorker worker() {
        return new FanOutWorker(
                new WorkerConfig("w", 4, Duration.ofSeconds(90), Duration.ofMinutes(3), Duration.ofSeconds(30), 4),
                store, downstream, projection,
                new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 1.0),
                clock, Runnable::run, projection);
    }

    private UpdateStatus statusOf(WorkKey key) {
        var row = projection.row(key).orElseThrow();
        String applied = row.trust() == Trust.TRUSTED ? row.state().appliedVersionId() : null;
        Set<OfferKey> declined = row.state() == null ? Set.of() : row.state().declinedOffers();
        return new UpdateEligibility(registry).evaluate(new EngagementBaseline(TPL, "CA", applied, declined));
    }

    @Test
    @DisplayName("A2: a decline recorded before migration travels with the baseline, so it is not re-offered")
    void backfilledDeclineIsRespected() {
        publish("v5", "v4", 5);
        OfferKey declinedBeforeMigration = new OfferKey("v4", "v5", "sha256:v5");
        projection.applyVerified(new EngagementTemplateState(UNVERIFIED_KNOWN, TPL, "CA", "v4", "sha256:v4", 3, T0,
                Set.of(declinedBeforeMigration)), 0);
        assertInstanceOf(LatestDeclined.class, statusOf(UNVERIFIED_KNOWN));
    }

    @Test
    @DisplayName("publish v5: trusted engagements are pending at once; only untrusted ones of this template get slow work")
    void publishToVisibleEndToEnd() {
        assertInstanceOf(Unknown.class, statusOf(SUSPECT));

        publish("v5", "v4", 5);
        // Fast path: no work item, no downstream call, visible on the next read.
        assertInstanceOf(Pending.class, statusOf(TRUSTED));
        assertEquals(0, downstream.calls.get());

        Progress p = planner(store, projection, 100).run(event("v5", 5), 10);
        assertEquals(State.COMPLETED, p.state());
        assertEquals(1, p.created(), "SUSPECT gets a new item");
        assertEquals(1, p.promoted(), "the queued backfill item of this template is promoted");
        assertTrue(store.get(TRUSTED).isEmpty());
        assertTrue(store.get(OTHER_TEMPLATE).isEmpty());
        assertEquals(Priority.BACKFILL, store.get(UNKNOWN_TEMPLATE).orElseThrow().priority(),
                "an engagement whose template is unknown cannot be attributed to this publish");

        downstream.reportRevision(SUSPECT, 2); // the load reports the engagement's current revision
        FanOutWorker w = worker();
        w.pollOnce();
        assertEquals(Status.COMPLETED, store.get(SUSPECT).orElseThrow().status());
        assertEquals(Status.COMPLETED, store.get(UNVERIFIED_KNOWN).orElseThrow().status());
        assertInstanceOf(Pending.class, statusOf(SUSPECT));
        assertInstanceOf(Pending.class, statusOf(UNVERIFIED_KNOWN));
    }

    @Test
    @DisplayName("a suspect engagement whose load reports an OLDER revision is dead-lettered, not silently completed")
    void baselineRegressionIsParkedForInvestigation() {
        publish("v5", "v4", 5);
        planner(store, projection, 100).run(event("v5", 5), 10);
        downstream.reportRevision(SUSPECT, 1); // projection holds revision 2: restore or out-of-band edit?
        worker().pollOnce();
        var item = store.get(SUSPECT).orElseThrow();
        assertEquals(Status.DEAD, item.status());
        assertTrue(item.lastError().startsWith("UNRESOLVED_BASELINE"));
        assertInstanceOf(Unknown.class, statusOf(SUSPECT), "never shown as up to date or pending");
    }

    @Test
    @DisplayName("several publishes of the same template cost one load per untrusted engagement, not one per publish")
    void repeatedPublishesDoNotMultiplyLoads() {
        publish("v5", "v4", 5);
        planner(store, projection, 100).run(event("v5", 5), 10);
        publish("v6", "v5", 6);
        planner(store, projection, 100).run(event("v6", 6), 10);
        downstream.reportRevision(SUSPECT, 2);
        worker().pollOnce();
        worker().pollOnce();
        assertEquals(3, downstream.calls.get(), "suspect + unverified-known + unknown-template backfill");
    }

    @Test
    @DisplayName("enumeration is paginated with a durable checkpoint and resumes where it stopped")
    void paginatedWithCheckpoint() {
        for (int i = 0; i < 5; i++) {
            projection.seedUnverified(new WorkKey("firm-p", "p" + i), TPL, i);
        }
        publish("v5", "v4", 5);
        PublishFanOutPlanner planner = planner(store, projection, 2);

        Progress first = planner.run(event("v5", 5), 1);
        assertEquals(State.IN_PROGRESS, first.state());
        assertEquals(1, first.pagesDone());

        Progress done = planner.run(event("v5", 5), 100);
        assertEquals(State.COMPLETED, done.state());
        assertEquals(4, done.pagesDone(), "7 candidates in pages of 2");
        assertEquals(7, done.created() + done.promoted() + done.unchanged());
    }

    @Test
    @DisplayName("duplicate delivery after completion is a no-op and does not even re-enumerate")
    void duplicateDeliveryAfterCompletion() {
        publish("v5", "v4", 5);
        AtomicInteger pageQueries = new AtomicInteger();
        AffectedEngagements counting = (t, m, c, l) -> {
            pageQueries.incrementAndGet();
            return projection.untrustedBaselines(t, m, c, l);
        };
        Progress once = planner(store, counting, 100).run(event("v5", 5), 10);
        Progress twice = planner(store, counting, 100).run(event("v5", 5), 10);
        assertEquals(once, twice);
        assertEquals(1, pageQueries.get());
    }

    @Test
    @DisplayName("crash mid-page: a restarted planner resumes from the last checkpoint, nothing lost or duplicated")
    void crashDuringEnumeration() {
        for (int i = 0; i < 4; i++) {
            projection.seedUnverified(new WorkKey("firm-p", "p" + i), TPL, i);
        }
        publish("v5", "v4", 5);
        AtomicInteger enqueues = new AtomicInteger();
        WorkStore crashing = new DelegatingStore(store) {
            @Override
            public WorkModel.EnqueueResult enqueue(WorkRequest r, java.time.Instant now) {
                if (enqueues.incrementAndGet() == 4) {
                    throw new SimulatedCrash("planner died mid-page");
                }
                return super.enqueue(r, now);
            }
        };
        assertThrows(SimulatedCrash.class, () -> planner(crashing, projection, 2).run(event("v5", 5), 10));
        assertEquals(1, progress.get(event("v5", 5).publicationId()).orElseThrow().pagesDone());

        Progress resumed = planner(store, projection, 2).run(event("v5", 5), 10);

        assertEquals(State.COMPLETED, resumed.state());
        List<WorkKey> expected = new ArrayList<>(List.of(SUSPECT, UNVERIFIED_KNOWN));
        for (int i = 0; i < 4; i++) {
            expected.add(new WorkKey("firm-p", "p" + i));
        }
        for (WorkKey k : expected) {
            var item = store.get(k).orElseThrow();
            assertEquals(Priority.PUBLISH_REPAIR, item.priority(), k.toString());
        }
        assertEquals(1, resumed.unchanged(), "the one item re-enqueued from the crashed page was a no-op");
    }

    @Test
    @DisplayName("concurrent duplicate deliveries share one checkpoint instead of restarting enumeration")
    void duplicateDeliveriesShareCheckpoint() {
        for (int i = 0; i < 4; i++) {
            projection.seedUnverified(new WorkKey("firm-p", "p" + i), TPL, i);
        }
        publish("v5", "v4", 5);
        List<String> cursorsSeen = new ArrayList<>();
        AffectedEngagements recording = (t, m, c, l) -> {
            cursorsSeen.add(String.valueOf(c));
            return projection.untrustedBaselines(t, m, c, l);
        };
        planner(store, recording, 2).run(event("v5", 5), 1);   // delivery A, one page
        planner(store, recording, 2).run(event("v5", 5), 1);   // delivery B continues
        assertEquals("null", cursorsSeen.get(0));
        assertTrue(!cursorsSeen.get(1).equals("null"), "B resumed from A's cursor");
        assertEquals(2, progress.get(event("v5", 5).publicationId()).orElseThrow().pagesDone());
    }

    @Test
    @DisplayName("a superseded publication stops; the newer publication covers the same engagements")
    void supersededStops() {
        publish("v5", "v4", 5);
        publish("v6", "v5", 6);
        Progress p = planner(store, projection, 100).run(event("v5", 5), 10);
        assertEquals(State.SUPERSEDED, p.state());
        assertTrue(store.get(SUSPECT).isEmpty());
    }

    @Test
    @DisplayName("a withdrawn publication stops its fan-out")
    void withdrawnStops() {
        publish("v5", "v4", 5);
        registry.withdraw(TPL, "v5");
        assertEquals(State.WITHDRAWN, planner(store, projection, 100).run(event("v5", 5), 10).state());
    }

    /** Forwarding WorkStore used to inject failures. */
    private static class DelegatingStore implements WorkStore {
        private final WorkStore d;

        DelegatingStore(WorkStore d) {
            this.d = d;
        }

        @Override
        public WorkModel.EnqueueResult enqueue(WorkRequest r, java.time.Instant now) {
            return d.enqueue(r, now);
        }

        @Override
        public java.util.Optional<WorkModel.Lease> tryClaim(String w, java.time.Instant now, Duration l, int m) {
            return d.tryClaim(w, now, l, m);
        }

        @Override
        public WorkModel.CompletionResult complete(WorkModel.Lease lease, java.time.Instant now) {
            return d.complete(lease, now);
        }

        @Override
        public boolean retryLater(WorkModel.Lease lease, java.time.Instant next, String error, java.time.Instant hold) {
            return d.retryLater(lease, next, error, hold);
        }

        @Override
        public boolean deadLetter(WorkModel.Lease lease, String reason, java.time.Instant hold) {
            return d.deadLetter(lease, reason, hold);
        }

        @Override
        public boolean replay(WorkKey key, java.time.Instant now) {
            return d.replay(key, now);
        }

        @Override
        public java.util.Optional<WorkModel.WorkItem> get(WorkKey key) {
            return d.get(key);
        }

        @Override
        public List<WorkModel.WorkItem> listByStatus(Status status, int limit) {
            return d.listByStatus(status, limit);
        }
    }
}
