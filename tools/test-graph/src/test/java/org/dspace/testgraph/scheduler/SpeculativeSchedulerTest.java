package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class SpeculativeSchedulerTest {

    private static final String MODULE = "dspace-api";

    private static ExecutionCandidate candidate(String testClass, TestType testType) {
        return new ExecutionCandidate(MODULE, testClass, testType, ImpactReason.DIRECT_CHANGE, 10L);
    }

    private static ExecutionCandidate candidate(
            String module, String testClass, TestType testType) {
        return new ExecutionCandidate(module, testClass, testType, ImpactReason.DIRECT_CHANGE, 10L);
    }

    private static ExecutionWave wave(int id, ExecutionCandidate... candidates) {
        return new ExecutionWave(id, List.of(candidates));
    }

    private static ExecutionState stateOf(SpeculativeScheduler scheduler, String testClass) {
        return scheduler.snapshot().stream()
                .filter(candidate -> candidate.identity().testClass().equals(testClass))
                .findFirst()
                .orElseThrow()
                .state();
    }

    @Test
    void lateWaveSubmittedWhileRunningExecutesAfterItWithoutCancellingIt() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler[] holder = new SpeculativeScheduler[1];
        List<ExecutionState> observedWhileRunning = new ArrayList<>();
        runner.onRun = task -> {
            if (task.identity().testClass().equals("org.dspace.a.FirstTest")) {
                observedWhileRunning.add(stateOf(holder[0], "org.dspace.a.FirstTest"));
                holder[0].submit(wave(2, candidate("org.dspace.a.LateTest", TestType.UNIT)));
            }
        };
        holder[0] = new SpeculativeScheduler(runner);

        List<TestExecutionResult> produced = holder[0].submitAndDrain(
                wave(1, candidate("org.dspace.a.FirstTest", TestType.UNIT)));

        assertEquals(List.of(ExecutionState.RUNNING), observedWhileRunning,
                "the running test must not be cancelled or reset by the late wave");
        assertEquals(
                List.of("org.dspace.a.FirstTest", "org.dspace.a.LateTest"),
                runner.executedTestClasses());
        assertEquals(2, produced.size());
        assertEquals(2, holder[0].completedIdentities().size());
    }

    @Test
    void duplicateCandidateAcrossWavesExecutesOnce() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        ExecutionCandidate duplicated = candidate("org.dspace.a.ATest", TestType.UNIT);

        scheduler.submit(wave(1, duplicated));
        scheduler.submit(wave(2, duplicated));
        List<TestExecutionResult> produced = scheduler.drain();

        assertEquals(1, runner.tasks.size());
        assertEquals(1, produced.size());
        assertEquals(1, scheduler.completedIdentities().size());
    }

    @Test
    void failureIsPreservedWhenLaterWaveResubmitsTheIdentity() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> List.of(task.identity().testClass().endsWith("BrokenTest")
                ? TestExecutionResult.failed(task.identity(), 1, 5L, "boom")
                : TestExecutionResult.done(task.identity(), 5L));
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);

        scheduler.submitAndDrain(wave(1, candidate("org.dspace.a.BrokenTest", TestType.UNIT)));
        scheduler.submitAndDrain(wave(2,
                candidate("org.dspace.a.BrokenTest", TestType.UNIT),
                candidate("org.dspace.a.OtherTest", TestType.UNIT)));

        assertEquals(1, runner.executionsOf("org.dspace.a.BrokenTest"));
        assertEquals(1, runner.executionsOf("org.dspace.a.OtherTest"));
        assertEquals(ExecutionState.FAILED, stateOf(scheduler, "org.dspace.a.BrokenTest"));
        assertEquals(1, scheduler.failures().size());
        assertEquals("boom", scheduler.failures().get(0).failureMessage());
    }

    @Test
    void fallbackAfterWaveOneWidensWithoutRerunningCompletedTests() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        ExecutionCandidate completed = candidate("org.dspace.a.ATest", TestType.UNIT);

        scheduler.submitAndDrain(wave(1, completed));
        List<TestExecutionResult> produced = scheduler.fallback(
                FallbackReason.GRAPH_UNAVAILABLE,
                List.of(wave(2, completed, candidate("org.dspace.a.BTest", TestType.UNIT))));

        assertEquals(1, runner.executionsOf("org.dspace.a.ATest"));
        assertEquals(1, runner.executionsOf("org.dspace.a.BTest"));
        assertEquals(1, produced.size());
        assertEquals(ExecutionState.DONE, stateOf(scheduler, "org.dspace.a.ATest"));
        assertEquals(FallbackReason.GRAPH_UNAVAILABLE, scheduler.fallbackReason());
    }

    @Test
    void emptyWaveExecutesNothing() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);

        List<TestExecutionResult> produced = scheduler.submitAndDrain(new ExecutionWave(1, List.of()));

        assertTrue(produced.isEmpty());
        assertTrue(runner.tasks.isEmpty());
        assertTrue(scheduler.snapshot().isEmpty());
    }

    @Test
    void orderingIsDeterministicRegardlessOfSubmissionOrder() throws Exception {
        FakeTestRunner forwardRunner = new FakeTestRunner();
        FakeTestRunner backwardRunner = new FakeTestRunner();
        SpeculativeScheduler forward = new SpeculativeScheduler(forwardRunner);
        SpeculativeScheduler backward = new SpeculativeScheduler(backwardRunner);
        ExecutionWave first = wave(1,
                candidate("org.dspace.b.BTest", TestType.UNIT),
                candidate("org.dspace.a.ATest", TestType.UNIT));
        ExecutionWave second = wave(2,
                candidate("dspace-server-webapp", "org.dspace.app.rest.ItemIT", TestType.INTEGRATION),
                candidate("org.dspace.c.CTest", TestType.UNIT));

        forward.submit(first);
        forward.submit(second);
        backward.submit(second);
        backward.submit(first);

        assertEquals(forwardRunner.executedTestClasses(), backwardRunner.executedTestClasses());
        assertEquals(forward.snapshot(), backward.snapshot());
        assertEquals(forward.drain(), backward.drain());
    }

    @Test
    void unitAndIntegrationCandidatesAreDispatchedAsSeparateGroups() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);

        scheduler.submitAndDrain(wave(1,
                candidate("org.dspace.a.ATest", TestType.UNIT),
                candidate("org.dspace.b.BTest", TestType.UNIT),
                candidate("org.dspace.c.CIT", TestType.INTEGRATION)));

        assertEquals(2, runner.tasks.size());
        assertEquals("test", runner.tasks.get(0).command().get(1));
        assertEquals("verify", runner.tasks.get(1).command().get(1));
        assertTrue(runner.tasks.get(0).command().contains(
                "-Dtest=org.dspace.a.ATest,org.dspace.b.BTest"));
        assertTrue(runner.tasks.get(1).command().contains("-Dit.test=org.dspace.c.CIT"));
    }

    @Test
    void runnerExceptionFailsTheGroupAndFailuresSurviveLaterWaves() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> {
            throw new IllegalStateException("maven exploded");
        };
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        ExecutionCandidate first = candidate("org.dspace.a.ATest", TestType.UNIT);
        ExecutionCandidate second = candidate("org.dspace.b.BTest", TestType.UNIT);

        List<TestExecutionResult> produced = scheduler.submitAndDrain(wave(1, first, second));
        List<TestExecutionResult> late = scheduler.submitAndDrain(wave(2, first));

        assertEquals(2, produced.size());
        assertTrue(produced.stream().allMatch(result -> result.state() == ExecutionState.FAILED));
        assertTrue(late.isEmpty(), "a failed identity is completed and must not run again");
        assertEquals(2, scheduler.failures().size());
        assertEquals(2, scheduler.completedIdentities().size());
        assertEquals(ExecutionState.FAILED, stateOf(scheduler, "org.dspace.a.ATest"));
    }

    @Test
    void lateWaveMergesMetadataMonotonicallyWithoutRerunning() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        ExecutionCandidate unit = candidate("org.dspace.a.ATest", TestType.UNIT);
        ExecutionCandidate integration = candidate("org.dspace.a.ATest", TestType.INTEGRATION);

        scheduler.submitAndDrain(wave(1, unit));
        scheduler.submitAndDrain(wave(2, integration));

        assertEquals(1, runner.executionsOf("org.dspace.a.ATest"));
        ScheduledCandidate scheduled = scheduler.snapshot().get(0);
        assertEquals(TestType.INTEGRATION, scheduled.candidate().testType(),
                "metadata merge keeps the broader execution type");
        assertEquals(ExecutionState.DONE, scheduled.state(), "observed state is never downgraded");
    }

    @Test
    void allSelectedCandidatesAreAccountedFor() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);

        scheduler.submitAndDrain(wave(1,
                candidate("org.dspace.a.ATest", TestType.UNIT),
                candidate("org.dspace.b.BTest", TestType.UNIT)));
        scheduler.submitAndDrain(wave(2,
                candidate("org.dspace.c.CIT", TestType.INTEGRATION)));

        assertEquals(3, scheduler.snapshot().size());
        assertEquals(3, scheduler.completedIdentities().size());
        assertEquals(3, scheduler.results().size());
        assertEquals(2, runner.tasks.size());
    }

    @Test
    void drainIsIdempotentAfterEverythingCompleted() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);

        scheduler.submitAndDrain(wave(1, candidate("org.dspace.a.ATest", TestType.UNIT)));

        assertTrue(scheduler.drain().isEmpty());
        assertEquals(1, runner.tasks.size());
    }

    @Test
    void fallbackRejectsNoneReasonAndNullWaves() throws Exception {
        SpeculativeScheduler scheduler = new SpeculativeScheduler(new FakeTestRunner());

        assertThrows(IllegalArgumentException.class,
                () -> scheduler.fallback(FallbackReason.NONE, List.of()));
        assertThrows(NullPointerException.class,
                () -> scheduler.fallback(FallbackReason.GRAPH_UNAVAILABLE, null));
    }

    @Test
    void rejectsNullWave() throws Exception {
        SpeculativeScheduler scheduler = new SpeculativeScheduler(new FakeTestRunner());

        assertThrows(NullPointerException.class, () -> scheduler.submit(null));
    }

    @Test
    void dispatcherThatReturnsNoResultMarksTheGroupFailedInsteadOfStrandingIt() throws Exception {
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                candidates -> List.of());

        List<TestExecutionResult> produced = scheduler.submitAndDrain(
                wave(1, candidate("org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, produced.size());
        assertEquals(ExecutionState.FAILED, produced.get(0).state());
        assertEquals(ExecutionState.FAILED, stateOf(scheduler, "org.dspace.a.ATest"));
        assertEquals(1, scheduler.failures().size());
    }

    @Test
    void dispatcherErrorPropagatesAndStopsDraining() throws Exception {
        List<String> dispatchedModules = new ArrayList<>();
        WaveDispatcher dispatcher = candidates -> {
            String module = candidates.get(0).module();
            dispatchedModules.add(module);
            if (module.equals("dspace-api")) {
                throw new AssertionError("dispatcher exploded");
            }
            return candidates.stream()
                    .map(candidate -> TestExecutionResult.done(candidate.identity(), 1L))
                    .toList();
        };
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(), dispatcher);
        scheduler.submit(wave(1, candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));
        scheduler.submit(wave(2, candidate(
                "dspace-server-webapp", "org.dspace.app.rest.ItemIT", TestType.INTEGRATION)));

        AssertionError thrown = assertThrows(AssertionError.class, scheduler::drain);

        assertEquals("dispatcher exploded", thrown.getMessage());
        assertEquals(List.of("dspace-api"), dispatchedModules,
                "a VM error stops dispatching, it is not converted into a result");
        assertTrue(scheduler.results().isEmpty(), "a VM error is never recorded as a test failure");
        assertEquals(ExecutionState.PENDING, stateOf(scheduler, "org.dspace.app.rest.ItemIT"));
    }

    @Test
    void concurrentDrainsAreSerializedToASingleGroupAtATime() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        TestRunner runner = task -> {
            String testClass = task.identity().testClass();
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            executed.add(testClass);
            try {
                if (testClass.equals("org.dspace.a.ATest")) {
                    firstStarted.countDown();
                    releaseFirst.await(10, TimeUnit.SECONDS);
                }
            } finally {
                active.decrementAndGet();
            }
            return List.of(TestExecutionResult.done(task.identity(), 1L));
        };
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        scheduler.submit(wave(1, candidate("org.dspace.a.ATest", TestType.UNIT)));
        scheduler.submit(wave(2, candidate(
                "dspace-server-webapp", "org.dspace.app.rest.ItemIT", TestType.INTEGRATION)));

        AtomicReference<List<TestExecutionResult>> firstResults = new AtomicReference<>();
        AtomicReference<List<TestExecutionResult>> secondResults = new AtomicReference<>();
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        Thread first = drainThread(scheduler, firstResults, unexpected, "drain-1");
        Thread second = drainThread(scheduler, secondResults, unexpected, "drain-2");
        first.start();
        try {
            assertTrue(firstStarted.await(10, TimeUnit.SECONDS));
            second.start();
            awaitParkedOnDrain(second);
        } finally {
            releaseFirst.countDown();
        }
        first.join(10_000);
        second.join(10_000);

        assertNull(unexpected.get(), "no drain may fail");
        assertTrue(!first.isAlive(), "drain-1 must finish");
        assertTrue(!second.isAlive(), "drain-2 must finish");
        assertEquals(1, maxActive.get(), "at most one group may run at a time");
        assertEquals(List.of("org.dspace.a.ATest", "org.dspace.app.rest.ItemIT"), executed);
        assertEquals(2, (int) Stream.concat(
                firstResults.get().stream(), secondResults.get().stream()).count());
    }

    @Test
    void drainWaitingForTheLockIsInterruptedPromptly() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        TestRunner runner = task -> {
            firstStarted.countDown();
            releaseFirst.await();
            return List.of(TestExecutionResult.done(task.identity(), 1L));
        };
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        scheduler.submit(wave(1, candidate("org.dspace.a.ATest", TestType.UNIT)));

        Thread first = new Thread(() -> {
            try {
                scheduler.drain();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "drain-1");
        AtomicReference<Throwable> secondOutcome = new AtomicReference<>();
        AtomicBoolean interruptFlagRestored = new AtomicBoolean();
        CountDownLatch secondDone = new CountDownLatch(1);
        Thread second = new Thread(() -> {
            try {
                scheduler.drain();
            } catch (InterruptedException e) {
                secondOutcome.set(e);
                interruptFlagRestored.set(Thread.currentThread().isInterrupted());
            } finally {
                secondDone.countDown();
            }
        }, "drain-2");
        first.start();
        try {
            assertTrue(firstStarted.await(10, TimeUnit.SECONDS));
            second.start();
            awaitParkedOnDrain(second);

            second.interrupt();

            assertTrue(secondDone.await(10, TimeUnit.SECONDS),
                    "an interrupted drain must stop waiting for the drain lock");
            assertInstanceOf(InterruptedException.class, secondOutcome.get());
            assertTrue(interruptFlagRestored.get(), "the interrupt flag must be restored");
            assertTrue(first.isAlive(), "drain-1 is still running its group");
        } finally {
            releaseFirst.countDown();
        }
        first.join(10_000);
        second.join(10_000);
        assertTrue(!first.isAlive());
        assertTrue(!second.isAlive());
    }

    @Test
    void drainFromInsideADrainReturnsEmptyWithoutDeadlock() {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        AtomicReference<List<TestExecutionResult>> nested = new AtomicReference<>();
        runner.onRun = task -> {
            try {
                nested.set(scheduler.drain());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };
        scheduler.submit(wave(1,
                candidate("org.dspace.a.ATest", TestType.UNIT),
                candidate("org.dspace.b.BIT", TestType.INTEGRATION)));

        List<TestExecutionResult> outer = assertTimeoutPreemptively(
                Duration.ofSeconds(10), scheduler::drain);

        assertEquals(List.of(), nested.get(),
                "a nested drain must not dispatch the next pending group");
        assertEquals(2, outer.size());
        assertEquals(2, runner.tasks.size());
    }

    private static Thread drainThread(
            SpeculativeScheduler scheduler,
            AtomicReference<List<TestExecutionResult>> results,
            AtomicReference<Throwable> unexpected,
            String name) {
        return new Thread(() -> {
            try {
                results.set(scheduler.drain());
            } catch (Throwable throwable) {
                unexpected.compareAndSet(null, throwable);
            }
        }, name);
    }

    /**
     * Waits until the thread is parked on the drain lock. A terminated thread
     * already broke serialization, and the caller's single-group assertion
     * reports it. The state is polled with an on-spin hint; the deadline only
     * guards against a hang, it asserts no timing behavior.
     */
    private static void awaitParkedOnDrain(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING) {
            if (thread.getState() == Thread.State.TERMINATED) {
                return;
            }
            assertTrue(System.nanoTime() < deadline,
                    thread.getName() + " never blocked on the drain lock");
            Thread.onSpinWait();
        }
    }

    @Test
    void interruptStopsDispatchAndLeavesLaterGroupsPendingAndResumable() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> {
            if (task.identity().testClass().equals("org.dspace.a.ATest")) {
                throw new InterruptedException("stopped");
            }
            return List.of(TestExecutionResult.done(task.identity(), 1L));
        };
        SpeculativeScheduler scheduler = new SpeculativeScheduler(runner);
        scheduler.submit(wave(1, candidate("org.dspace.a.ATest", TestType.UNIT)));
        scheduler.submit(wave(2, candidate("org.dspace.b.BIT", TestType.INTEGRATION)));

        try {
            scheduler.drain();

            assertEquals(1, runner.tasks.size(), "no group may run after an interrupt");
            assertEquals(ExecutionState.FAILED, stateOf(scheduler, "org.dspace.a.ATest"));
            assertEquals(ExecutionState.PENDING, stateOf(scheduler, "org.dspace.b.BIT"));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        List<TestExecutionResult> resumed = scheduler.drain();
        assertEquals(1, resumed.size());
        assertEquals(ExecutionState.DONE, stateOf(scheduler, "org.dspace.b.BIT"));
    }

    @Test
    void historicalEnrichmentOrdersPendingGroupsByPriority() throws Exception {
        FakeTestHistorySource history = new FakeTestHistorySource()
                .withHistory("dspace-api", "org.dspace.a.SlowCleanTest",
                        4, 0, 5000.0, ExecutionState.DONE)
                .withHistory("dspace-server-webapp", "org.dspace.b.FastFailingTest",
                        4, 4, 1000.0, ExecutionState.FAILED);
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(runner),
                new RiskEnrichmentStage(history));

        scheduler.submitAndDrain(wave(1,
                candidate("dspace-api", "org.dspace.a.SlowCleanTest", TestType.UNIT),
                candidate("dspace-server-webapp", "org.dspace.b.FastFailingTest", TestType.UNIT)));

        assertEquals(
                List.of("org.dspace.b.FastFailingTest", "org.dspace.a.SlowCleanTest"),
                runner.executedTestClasses(),
                "the faster, riskier test must run before the slow clean one");
        assertEquals(2, scheduler.enrichments().size());
    }

    @Test
    void flakyTestIsDeprioritizedButStillExecutedAndReported() throws Exception {
        FakeTestHistorySource history = new FakeTestHistorySource()
                .withHistory("dspace-api", "org.dspace.a.FlakyTest",
                        4, 2, 100.0, ExecutionState.DONE)
                .withExecutions("dspace-api", "org.dspace.a.FlakyTest",
                        ExecutionState.DONE, ExecutionState.FAILED,
                        ExecutionState.DONE, ExecutionState.FAILED)
                .withHistory("dspace-server-webapp", "org.dspace.b.StableTest",
                        4, 0, 5000.0, ExecutionState.DONE);
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> task.identities().stream()
                .map(identity -> identity.testClass().endsWith("FlakyTest")
                        ? TestExecutionResult.failed(identity, 1, 10L, "flaky boom")
                        : TestExecutionResult.done(identity, 10L))
                .toList();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(runner),
                new RiskEnrichmentStage(history));

        scheduler.submitAndDrain(wave(1,
                candidate("dspace-api", "org.dspace.a.FlakyTest", TestType.UNIT),
                candidate("dspace-server-webapp", "org.dspace.b.StableTest", TestType.UNIT)));

        assertEquals(
                List.of("org.dspace.b.StableTest", "org.dspace.a.FlakyTest"),
                runner.executedTestClasses(),
                "a flaky test is deprioritized, not silently skipped");
        assertEquals(2, scheduler.completedIdentities().size());
        assertEquals(1, scheduler.failures().size());
        assertEquals(1, scheduler.flakyFailures().size(),
                "a flaky failure stays a failure but is attributed, not silent");
        assertEquals(1, scheduler.flakyTests().size());
        RiskEnrichmentStage.Enrichment flaky = scheduler.flakyTests().get(0);
        assertEquals("org.dspace.a.FlakyTest", flaky.identity().testClass());
        assertTrue(flaky.flakyReasons().stream()
                .anyMatch(reason -> reason.contains("alternating")));
    }

    @Test
    void emptyHistoryKeepsDeterministicIdentityOrder() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(runner),
                new RiskEnrichmentStage(TestHistorySource.empty()));

        scheduler.submitAndDrain(wave(1,
                candidate("dspace-server-webapp", "org.dspace.b.BTest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(
                List.of("org.dspace.a.ATest", "org.dspace.b.BTest"),
                runner.executedTestClasses());
        assertTrue(scheduler.enrichments().stream()
                .noneMatch(RiskEnrichmentStage.Enrichment::hasHistory));
    }

    @Test
    void laterWaveReenrichesTheIdentityFromMergedMetadata() throws Exception {
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(runner),
                new RiskEnrichmentStage(TestHistorySource.empty()));
        ExecutionCandidate transitive = new ExecutionCandidate(
                MODULE, "org.dspace.a.ATest", TestType.UNIT,
                ImpactReason.TRANSITIVE_DEPENDENCY, 10L);

        scheduler.submitAndDrain(wave(1, transitive));
        assertEquals(0.325,
                scheduler.enrichment(transitive.identity()).orElseThrow().riskScore(), 1e-12);

        scheduler.submit(wave(2, candidate("org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(0.55,
                scheduler.enrichment(transitive.identity()).orElseThrow().riskScore(), 1e-12,
                "the direct impact of the later wave must replace the transitive signal");
    }

    @Test
    void historySourceFailureDegradesToNoHistoryAndStillDispatches() throws Exception {
        TestHistorySource failing = new TestHistorySource() {
            @Override
            public Optional<TestHistory> history(TestIdentity identity) {
                throw new IllegalStateException("history store unavailable");
            }

            @Override
            public List<TestExecution> executions(TestIdentity identity) {
                throw new IllegalStateException("history store unavailable");
            }
        };
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(runner),
                new RiskEnrichmentStage(failing));

        List<TestExecutionResult> produced = scheduler.submitAndDrain(wave(1,
                candidate("org.dspace.a.ATest", TestType.UNIT),
                candidate("org.dspace.b.BTest", TestType.INTEGRATION)));

        assertEquals(2, produced.size(),
                "a history failure must never drop an already selected test");
        assertEquals(
                List.of("org.dspace.a.ATest", "org.dspace.b.BTest"),
                runner.executedTestClasses());
        assertEquals(2, scheduler.enrichments().size());
        assertTrue(scheduler.enrichments().stream()
                .noneMatch(RiskEnrichmentStage.Enrichment::hasHistory));
        assertEquals(2, scheduler.enrichmentDegradations().size(),
                "the degradation is recorded per identity, not swallowed");
        assertTrue(scheduler.enrichmentDegradations().stream()
                .allMatch(degradation -> degradation.reason().contains("history store unavailable")));
    }

    @Test
    void mixedHistoricalAndDegradedEnrichmentsShareOneTotalOrder() throws Exception {
        // Identity order is m-a < m-b < m-c. Historical priority says
        // m-c > m-b(degraded) > m-a, so the old "fall back to identity order
        // when either side has no enrichment" comparator forms the cycle
        // m-a < m-b < m-c < m-a.
        FakeTestHistorySource histories = new FakeTestHistorySource()
                .withHistory("m-a", "ATest", 4, 0, 5000.0, ExecutionState.DONE)
                .withHistory("m-c", "CTest", 4, 4, 1000.0, ExecutionState.FAILED);
        TestIdentity broken = new TestIdentity("m-b", "BTest");
        TestHistorySource mixed = new TestHistorySource() {
            @Override
            public Optional<TestHistory> history(TestIdentity identity) {
                if (identity.equals(broken)) {
                    throw new IllegalStateException("partial history");
                }
                return histories.history(identity);
            }

            @Override
            public List<TestExecution> executions(TestIdentity identity) {
                if (identity.equals(broken)) {
                    throw new IllegalStateException("partial history");
                }
                return histories.executions(identity);
            }
        };
        FakeTestRunner runner = new FakeTestRunner();
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(runner),
                new RiskEnrichmentStage(mixed));

        scheduler.submitAndDrain(wave(1,
                candidate("m-a", "ATest", TestType.UNIT),
                candidate("m-b", "BTest", TestType.UNIT),
                candidate("m-c", "CTest", TestType.UNIT)));

        assertEquals(
                List.of("m-c", "m-b", "m-a"),
                runner.tasks.stream()
                        .map(task -> task.identities().get(0).module())
                        .toList(),
                "every entry must be compared in the same priority key space");
    }

    @Test
    void resubmittingAnUnchangedCandidateReusesTheCachedEnrichment() throws Exception {
        AtomicInteger historyCalls = new AtomicInteger();
        AtomicInteger executionCalls = new AtomicInteger();
        TestHistorySource counting = new TestHistorySource() {
            @Override
            public Optional<TestHistory> history(TestIdentity identity) {
                historyCalls.incrementAndGet();
                return Optional.empty();
            }

            @Override
            public List<TestExecution> executions(TestIdentity identity) {
                executionCalls.incrementAndGet();
                return List.of();
            }
        };
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(new FakeTestRunner()),
                new RiskEnrichmentStage(counting));
        ExecutionCandidate repeated = candidate("org.dspace.a.ATest", TestType.UNIT);

        scheduler.submit(wave(1, repeated));
        scheduler.submit(wave(2, repeated));

        assertEquals(1, historyCalls.get(), "history is queried once per identity");
        assertEquals(1, executionCalls.get(), "executions are queried once per identity");
    }

    @Test
    void enrichmentQueriesDoNotHoldTheSchedulerMonitor() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TestHistorySource blocking = new TestHistorySource() {
            @Override
            public Optional<TestHistory> history(TestIdentity identity) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Optional.empty();
            }

            @Override
            public List<TestExecution> executions(TestIdentity identity) {
                return List.of();
            }
        };
        SpeculativeScheduler scheduler = new SpeculativeScheduler(
                new CandidateMerger(),
                new WaveExecutor(new FakeTestRunner()),
                new RiskEnrichmentStage(blocking));
        Thread submitter = new Thread(
                () -> scheduler.submit(wave(1, candidate("org.dspace.a.ATest", TestType.UNIT))),
                "m3-submitter");
        submitter.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the history query must start");
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                CompletableFuture<List<ScheduledCandidate>> snapshot =
                        CompletableFuture.supplyAsync(scheduler::snapshot, executor);
                assertEquals(1, snapshot.get(2, TimeUnit.SECONDS).size(),
                        "snapshot() must not block behind a history query");
            }
        } finally {
            release.countDown();
        }
        submitter.join(5000);
    }
}
