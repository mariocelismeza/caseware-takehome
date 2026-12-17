package com.caseware.updates.fanout;

import static com.caseware.updates.fanout.TestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.caseware.updates.fanout.ProjectionSink.InMemoryProjection;
import com.caseware.updates.fanout.TestSupport.FakeClock;
import com.caseware.updates.fanout.TestSupport.FakeDownstream;
import com.caseware.updates.fanout.TestSupport.FakeDownstream.Step;
import com.caseware.updates.fanout.TestSupport.SimulatedCrash;
import com.caseware.updates.fanout.WorkModel.Priority;
import com.caseware.updates.fanout.WorkModel.Status;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import com.caseware.updates.fanout.WorkModel.WorkerConfig;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Runs the shared contract against each adapter, plus restart behaviour on the durable one. */
class StoreAdapterTests {

    @Nested
    class InMemory extends WorkStoreContractTest {
        @Override
        WorkStore newStore(int permits, Duration quarantine) {
            return new InMemoryWorkStore(permits, quarantine);
        }

        @Override
        WorkStore anotherInstance(WorkStore store) {
            return store; // a single in-process fake; JDBC covers separate instances
        }
    }

    @Nested
    class Jdbc extends WorkStoreContractTest {
        private final java.util.Map<WorkStore, String> urls = new java.util.IdentityHashMap<>();
        private final java.util.Map<WorkStore, Integer> permitCounts = new java.util.IdentityHashMap<>();

        @Override
        WorkStore newStore(int permits, Duration quarantine) {
            String url = freshDatabase();
            WorkStore s = new JdbcWorkStore(connectionsTo(url), permits, quarantine);
            urls.put(s, url);
            permitCounts.put(s, permits);
            return s;
        }

        @Override
        WorkStore anotherInstance(WorkStore store) {
            return new JdbcWorkStore(connectionsTo(urls.get(store)), permitCounts.get(store));
        }

        @Test
        @DisplayName("worker process crash and restart: a new store instance resumes from durable state")
        void crashAndRestartResumesFromDurableState() {
            String url = freshDatabase();
            FakeClock clock = new FakeClock(T0);
            FakeDownstream downstream = new FakeDownstream();
            InMemoryProjection projection = new InMemoryProjection();
            WorkKey key = new WorkKey("firm-eu-1", "eng-42");

            JdbcWorkStore beforeCrash = new JdbcWorkStore(connectionsTo(url), 5);
            beforeCrash.enqueue(new WorkRequest(key, 9, Priority.PUBLISH_REPAIR, 0), T0);
            downstream.script(key, Step.CRASH_AFTER_EFFECT);
            FanOutWorker first = newWorker("pod-1", beforeCrash, downstream, projection, clock);
            try {
                first.pollOnce();
            } catch (SimulatedCrash expected) {
                // process died after the downstream succeeded; nothing acknowledged
            }

            // "Restart": brand-new store instance and worker; only the database survives.
            JdbcWorkStore afterRestart = new JdbcWorkStore(connectionsTo(url), 5);
            assertEquals(Status.LEASED, afterRestart.get(key).orElseThrow().status());
            FanOutWorker second = newWorker("pod-2", afterRestart, downstream, projection, clock);
            assertEquals(0, second.pollOnce(), "lease still held by the dead pod");

            clock.advance(Duration.ofMinutes(3));
            assertEquals(1, second.pollOnce());
            assertEquals(Status.COMPLETED, afterRestart.get(key).orElseThrow().status());
            assertEquals(9, afterRestart.get(key).orElseThrow().completedGeneration());
            assertEquals(1, downstream.executions.get(), "no second rehydration thanks to the idempotency key");
            assertTrue(projection.get(key).isPresent());
        }

        private FanOutWorker newWorker(String id, WorkStore store, FakeDownstream ds,
                InMemoryProjection projection, FakeClock clock) {
            return new FanOutWorker(
                    new WorkerConfig(id, 2, Duration.ofSeconds(90), Duration.ofMinutes(3), Duration.ofSeconds(30), 4),
                    store, ds, projection,
                    new BackoffPolicy(Duration.ofSeconds(30), Duration.ofMinutes(30), () -> 0.5),
                    clock, Runnable::run);
        }
    }

    static String freshDatabase() {
        return "jdbc:h2:mem:work-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000";
    }

    static JdbcWorkStore.ConnectionFactory connectionsTo(String url) {
        return () -> DriverManager.getConnection(url, "sa", "");
    }
}
