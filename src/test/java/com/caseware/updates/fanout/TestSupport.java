package com.caseware.updates.fanout;

import com.caseware.updates.fanout.WorkModel.WorkKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Deterministic test doubles: a settable clock, a scriptable downstream, and a simulated crash. */
final class TestSupport {
    private TestSupport() {}

    static final Instant T0 = Instant.parse("2026-03-02T09:00:00Z");

    /** Models abrupt process death. Workers only catch Exception, so this escapes like a kill -9. */
    static final class SimulatedCrash extends Error {
        private static final long serialVersionUID = 1L;

        SimulatedCrash(String where) {
            super("simulated crash " + where);
        }
    }

    /** Executor that only queues tasks, to model a worker stalled between claim and call. */
    static final class DeferredExecutor implements java.util.concurrent.Executor {
        private final java.util.List<Runnable> queued = new java.util.ArrayList<>();

        @Override
        public void execute(Runnable task) {
            queued.add(task);
        }

        void runAll() {
            java.util.List<Runnable> copy = new java.util.ArrayList<>(queued);
            queued.clear();
            copy.forEach(Runnable::run);
        }
    }

    static final class FakeClock extends Clock {
        private volatile Instant now;

        FakeClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /**
     * Fake of engagement management's slow "load and report template state" call. Honors the
     * idempotency contract: a repeated idempotency key returns the cached result without a second
     * (expensive) rehydration. Tracks calls, real executions and peak concurrency.
     */
    static final class FakeDownstream implements Downstream {
        enum Step { OK, TRANSIENT, TIMEOUT, THROTTLED, PERMANENT, CRASH_BEFORE_EFFECT, CRASH_AFTER_EFFECT }

        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger executions = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger peakInFlight = new AtomicInteger();
        final Map<String, Integer> executionsByIdempotencyKey = new ConcurrentHashMap<>();
        private final Map<String, EngagementTemplateState> cacheByIdempotencyKey = new ConcurrentHashMap<>();
        private final Map<WorkKey, Deque<Step>> script = new ConcurrentHashMap<>();
        private final Map<WorkKey, Long> reportedRevision = new ConcurrentHashMap<>();
        private volatile long simulatedWorkMillis = 0;
        private volatile Runnable duringNextExecution;

        void script(WorkKey key, Step... steps) {
            script.computeIfAbsent(key, k -> new ArrayDeque<>()).addAll(java.util.List.of(steps));
        }

        void reportRevision(WorkKey key, long revision) {
            reportedRevision.put(key, revision);
        }

        void simulateWork(Duration d) {
            simulatedWorkMillis = d.toMillis();
        }

        /** Runs once, inside the next real execution, while that call counts as in flight. */
        void duringNextExecution(Runnable hook) {
            duringNextExecution = hook;
        }

        @Override
        public EngagementTemplateState readTemplateState(Request request) {
            calls.incrementAndGet();
            Deque<Step> steps = script.get(request.key());
            Step step = steps == null || steps.isEmpty() ? Step.OK : steps.poll();
            switch (step) {
                case CRASH_BEFORE_EFFECT -> throw new SimulatedCrash("before downstream completed");
                case TRANSIENT -> throw new TransientDownstreamException("503 from engagement service", null);
                case TIMEOUT -> throw TransientDownstreamException.outcomeUnknown("client timeout after 90 s");
                case THROTTLED -> throw new TransientDownstreamException("429", Duration.ofMinutes(2));
                case PERMANENT -> throw new PermanentDownstreamException("404 engagement deleted");
                default -> { }
            }
            EngagementTemplateState cached = cacheByIdempotencyKey.get(request.idempotencyKey());
            if (cached == null) {
                int now = inFlight.incrementAndGet();
                peakInFlight.accumulateAndGet(now, Math::max);
                try {
                    Runnable hook = duringNextExecution;
                    duringNextExecution = null;
                    if (hook != null) {
                        hook.run();
                    }
                    if (simulatedWorkMillis > 0) {
                        Thread.sleep(simulatedWorkMillis);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw TransientDownstreamException.outcomeUnknown("interrupted");
                } finally {
                    inFlight.decrementAndGet();
                }
                executions.incrementAndGet();
                executionsByIdempotencyKey.merge(request.idempotencyKey(), 1, Integer::sum);
                cached = new EngagementTemplateState(request.key(), "AUDIT", "CA", "v4", "sha256:v4",
                        reportedRevision.getOrDefault(request.key(), 1L), T0);
                cacheByIdempotencyKey.put(request.idempotencyKey(), cached);
            }
            if (step == Step.CRASH_AFTER_EFFECT) {
                throw new SimulatedCrash("after downstream succeeded, before completion was recorded");
            }
            return cached;
        }
    }
}
