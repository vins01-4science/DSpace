package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link WorkerPool}: concurrent module execution, per-type
 * capacities, failure propagation, deduplication and incremental results.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class WorkerPoolTest {

    private static final WorkerPool.Config TWO_UNIT_WORKERS = new WorkerPool.Config(2, 2, 0);

    private static ExecutionCandidate candidate(String module, String testClass, TestType type) {
        return new ExecutionCandidate(module, testClass, type, ImpactReason.DIRECT_CHANGE, 10L);
    }

    private static ModuleExecutionGroup group(String module, TestType type, String... testClasses) {
        List<ExecutionCandidate> candidates = new ArrayList<>();
        for (String testClass : testClasses) {
            candidates.add(candidate(module, testClass, type));
        }
        return new ModuleExecutionGroup(module, type, candidates);
    }

    private static List<TestExecutionResult> done(ModuleExecutionGroup group) {
        return group.candidates().stream()
                .map(candidate -> TestExecutionResult.done(candidate.identity(), 1L))
                .toList();
    }

    private static List<TestIdentity> identities(List<TestExecutionResult> results) {
        return results.stream().map(TestExecutionResult::identity).toList();
    }

    @Test
    void runsIndependentModulesConcurrently() {
        CyclicBarrier barrier = new CyclicBarrier(2);
        WorkerPool.GroupWorker worker = group -> {
            barrier.await();
            return done(group);
        };

        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            List<TestExecutionResult> results = assertTimeoutPreemptively(
                    Duration.ofSeconds(15),
                    () -> pool.executeAll(
                            List.of(
                                    group("m1", TestType.UNIT, "ATest"),
                                    group("m2", TestType.UNIT, "BTest")),
                            worker));

            assertEquals(2, results.size());
            assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
        }
    }

    @Test
    void unitAndIntegrationCapacityAreIndependent() throws Exception {
        CountDownLatch unitStarted = new CountDownLatch(1);
        CountDownLatch integrationStarted = new CountDownLatch(1);
        CountDownLatch releaseUnit = new CountDownLatch(1);
        CountDownLatch secondUnitStarted = new CountDownLatch(1);

        WorkerPool.GroupWorker worker = group -> {
            if (group.testType() == TestType.INTEGRATION) {
                assertTrue(unitStarted.await(10, TimeUnit.SECONDS), "the unit group must start");
                integrationStarted.countDown();
            } else if (group.module().equals("m1")) {
                unitStarted.countDown();
                assertTrue(integrationStarted.await(10, TimeUnit.SECONDS),
                        "integration must run while the unit capacity is exhausted");
                releaseUnit.await(10, TimeUnit.SECONDS);
            } else {
                secondUnitStarted.countDown();
            }
            return done(group);
        };

        try (WorkerPool pool = new WorkerPool(new WorkerPool.Config(2, 1, 1))) {
            CompletableFuture<List<TestExecutionResult>> firstUnit =
                    pool.submit(group("m1", TestType.UNIT, "ATest"), worker);
            CompletableFuture<List<TestExecutionResult>> integration =
                    pool.submit(group("m1", TestType.INTEGRATION, "AIT"), worker);
            CompletableFuture<List<TestExecutionResult>> secondUnit =
                    pool.submit(group("m2", TestType.UNIT, "BTest"), worker);

            assertEquals(
                    ExecutionState.DONE,
                    integration.get(10, TimeUnit.SECONDS).get(0).state());
            assertEquals(1, secondUnitStarted.getCount(),
                    "a second unit group must wait for the unit capacity");

            releaseUnit.countDown();
            assertEquals(ExecutionState.DONE, firstUnit.get(10, TimeUnit.SECONDS).get(0).state());
            assertEquals(ExecutionState.DONE, secondUnit.get(10, TimeUnit.SECONDS).get(0).state());
        }
    }

    @Test
    void workerFailureMarksEveryCandidateFailedAndThePoolStaysUsable() {
        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            List<TestExecutionResult> failed = pool.submit(
                            group("m1", TestType.UNIT, "ATest", "BTest"),
                            group -> {
                                throw new IllegalStateException("boom");
                            })
                    .join();

            assertEquals(2, failed.size());
            assertTrue(failed.stream().allMatch(result -> result.state() == ExecutionState.FAILED));
            assertTrue(failed.stream().allMatch(result -> result.failureMessage().contains("boom")));

            List<TestExecutionResult> recovered = pool.submit(
                            group("m2", TestType.UNIT, "CTest"), WorkerPoolTest::done)
                    .join();
            assertEquals(ExecutionState.DONE, recovered.get(0).state());
            assertEquals(3, pool.results().size());
        }
    }

    @Test
    void workerReturningNoResultsMarksCandidatesFailed() {
        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            List<TestExecutionResult> results = pool.submit(
                            group("m1", TestType.UNIT, "ATest"), group -> null)
                    .join();

            assertEquals(1, results.size());
            assertEquals(ExecutionState.FAILED, results.get(0).state());
            assertTrue(results.get(0).failureMessage().contains("no results"));
        }
    }

    @Test
    void missingResultsAreFilledAndForeignResultsIgnored() {
        ModuleExecutionGroup group = group("m1", TestType.UNIT, "ATest", "BTest");
        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            List<TestExecutionResult> results = pool.submit(group, g -> List.of(
                            TestExecutionResult.done(new TestIdentity("m1", "ATest"), 1L),
                            TestExecutionResult.done(new TestIdentity("m9", "XTest"), 1L)))
                    .join();

            assertEquals(
                    List.of(new TestIdentity("m1", "ATest"), new TestIdentity("m1", "BTest")),
                    identities(results));
            assertEquals(ExecutionState.DONE, results.get(0).state());
            assertEquals(ExecutionState.FAILED, results.get(1).state());
            assertEquals(2, pool.results().size());
        }
    }

    @Test
    void duplicateTestIsExecutedOnceAndBothCallersSeeTheResult() {
        AtomicInteger invocations = new AtomicInteger();
        WorkerPool.GroupWorker worker = group -> {
            invocations.incrementAndGet();
            return done(group);
        };

        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            ModuleExecutionGroup group = group("m1", TestType.UNIT, "ATest");
            List<TestExecutionResult> first = pool.submit(group, worker).join();
            List<TestExecutionResult> second = pool.submit(group, worker).join();

            assertEquals(1, invocations.get());
            assertEquals(first, second, "a duplicate submission must see the existing result");
            assertEquals(1, pool.results().size());
        }
    }

    @Test
    void duplicateSubmissionWaitsForTheInFlightGroup() throws Exception {
        AtomicInteger invocations = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            ModuleExecutionGroup group = group("m1", TestType.UNIT, "ATest");
            CompletableFuture<List<TestExecutionResult>> first = pool.submit(group, g -> {
                invocations.incrementAndGet();
                started.countDown();
                release.await();
                return done(g);
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));

            CompletableFuture<List<TestExecutionResult>> duplicate = pool.submit(group, g -> {
                invocations.incrementAndGet();
                return done(g);
            });
            assertFalse(duplicate.isDone(),
                    "a duplicate submission must wait for the in-flight group, not return empty");

            release.countDown();
            assertEquals(ExecutionState.DONE, first.get(10, TimeUnit.SECONDS).get(0).state());
            List<TestExecutionResult> duplicateResults = duplicate.get(10, TimeUnit.SECONDS);
            assertEquals(1, duplicateResults.size());
            assertEquals(ExecutionState.DONE, duplicateResults.get(0).state());
            assertEquals(1, invocations.get());
        }
    }

    @Test
    void concurrentDuplicateSubmissionsExecuteOnce() throws Exception {
        AtomicInteger invocations = new AtomicInteger();
        WorkerPool.GroupWorker worker = group -> {
            invocations.incrementAndGet();
            return done(group);
        };
        ModuleExecutionGroup group = group("m1", TestType.UNIT, "ATest");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService submitters = Executors.newFixedThreadPool(2);

        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            Callable<List<TestExecutionResult>> submit = () -> {
                start.await();
                return pool.submit(group, worker).get(10, TimeUnit.SECONDS);
            };
            Future<List<TestExecutionResult>> first = submitters.submit(submit);
            Future<List<TestExecutionResult>> second = submitters.submit(submit);
            start.countDown();

            assertEquals(1, first.get(10, TimeUnit.SECONDS).size());
            assertEquals(1, second.get(10, TimeUnit.SECONDS).size());

            assertEquals(1, invocations.get());
            assertEquals(1, pool.results().size());
        } finally {
            submitters.shutdownNow();
        }
    }

    @Test
    void lateCandidatesAreAddedWithoutLosingEarlierResults() {
        AtomicInteger invocations = new AtomicInteger();
        WorkerPool.GroupWorker worker = group -> {
            invocations.incrementAndGet();
            return done(group);
        };

        try (WorkerPool pool = new WorkerPool(new WorkerPool.Config(2, 1, 1))) {
            pool.submit(group("m1", TestType.UNIT, "ATest"), worker).join();
            assertEquals(List.of(new TestIdentity("m1", "ATest")), identities(pool.results()));

            pool.submit(group("m0", TestType.INTEGRATION, "ZIT"), worker).join();
            pool.submit(group("m1", TestType.UNIT, "BTest"), worker).join();

            assertEquals(
                    List.of(
                            new TestIdentity("m0", "ZIT"),
                            new TestIdentity("m1", "ATest"),
                            new TestIdentity("m1", "BTest")),
                    identities(pool.results()));
            assertEquals(3, invocations.get(), "an already executed test must not run again");
        }
    }

    @Test
    void resultsAreSortedByIdentityRegardlessOfCompletionOrder() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        WorkerPool.GroupWorker worker = group -> {
            if (group.module().equals("m2")) {
                firstStarted.await();
                secondDone.countDown();
            } else {
                firstStarted.countDown();
                secondDone.await();
            }
            return done(group);
        };

        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            assertTimeoutPreemptively(
                    Duration.ofSeconds(15),
                    () -> pool.executeAll(
                            List.of(
                                    group("m2", TestType.UNIT, "ZTest"),
                                    group("m1", TestType.UNIT, "ATest")),
                            worker));

            assertEquals(
                    List.of(new TestIdentity("m1", "ATest"), new TestIdentity("m2", "ZTest")),
                    identities(pool.results()));
        }
    }

    @Test
    void configRejectsImpossibleCapacities() {
        assertThrows(IllegalArgumentException.class, () -> new WorkerPool.Config(0, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new WorkerPool.Config(2, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> new WorkerPool.Config(1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new WorkerPool.Config(1, 1, 1));
    }

    @Test
    void rejectsSubmissionsForATypeWithoutCapacity() {
        try (WorkerPool pool = new WorkerPool(new WorkerPool.Config(1, 1, 0))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> pool.submit(group("m1", TestType.INTEGRATION, "AIT"), WorkerPoolTest::done));

            List<TestExecutionResult> unit = pool.submit(
                            group("m1", TestType.UNIT, "ATest"), WorkerPoolTest::done)
                    .join();
            assertEquals(1, unit.size(), "a rejected submission must not claim identities");
        }
    }

    @Test
    void closeIsIdempotentAndRejectsNewSubmissions() {
        WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS);
        pool.close();
        pool.close();

        assertTrue(pool.isClosed());
        assertThrows(
                IllegalStateException.class,
                () -> pool.submit(group("m1", TestType.UNIT, "ATest"), WorkerPoolTest::done));
    }

    @Test
    void closeWhileGroupRunsCompletesTheQueuedFuture() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WorkerPool pool = new WorkerPool(new WorkerPool.Config(1, 1, 0), Duration.ofMillis(200));

        try {
            CompletableFuture<List<TestExecutionResult>> first = pool.submit(
                    group("m1", TestType.UNIT, "ATest"),
                    g -> {
                        running.countDown();
                        release.await();
                        return done(g);
                    });
            assertTrue(running.await(10, TimeUnit.SECONDS));
            CompletableFuture<List<TestExecutionResult>> queued =
                    pool.submit(group("m2", TestType.UNIT, "BTest"), WorkerPoolTest::done);

            pool.close();

            List<TestExecutionResult> queuedResults = queued.get(10, TimeUnit.SECONDS);
            assertEquals(1, queuedResults.size());
            assertEquals(ExecutionState.FAILED, queuedResults.get(0).state());
            assertTrue(queuedResults.get(0).failureMessage().contains("closed"),
                    "an abandoned group must say why: " + queuedResults.get(0).failureMessage());

            List<TestExecutionResult> firstResults = first.get(10, TimeUnit.SECONDS);
            assertEquals(ExecutionState.FAILED, firstResults.get(0).state());
            assertEquals(2, pool.results().size());
        } finally {
            release.countDown();
            pool.close();
        }
    }

    @Test
    void closeFromWorkerThreadDoesNotDeadlockAndQueuedGroupsStillRun() throws Exception {
        AtomicReference<WorkerPool> self = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch closeNow = new CountDownLatch(1);
        WorkerPool pool = new WorkerPool(new WorkerPool.Config(1, 1, 0), Duration.ofSeconds(5));
        self.set(pool);

        try {
            CompletableFuture<List<TestExecutionResult>> first = pool.submit(
                    group("m1", TestType.UNIT, "ATest"),
                    g -> {
                        started.countDown();
                        closeNow.await();
                        self.get().close();
                        return done(g);
                    });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            CompletableFuture<List<TestExecutionResult>> second =
                    pool.submit(group("m2", TestType.UNIT, "BTest"), WorkerPoolTest::done);
            closeNow.countDown();

            assertEquals(ExecutionState.DONE, first.get(10, TimeUnit.SECONDS).get(0).state());
            assertEquals(ExecutionState.DONE, second.get(10, TimeUnit.SECONDS).get(0).state());
            assertTrue(pool.isClosed());
        } finally {
            closeNow.countDown();
            pool.close();
        }
    }

    @Test
    void concurrentCloseBothWaitForTheRunningGroup() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WorkerPool pool = new WorkerPool(new WorkerPool.Config(1, 1, 0), Duration.ofSeconds(20));
        ExecutorService closers = Executors.newFixedThreadPool(2);

        try {
            CompletableFuture<List<TestExecutionResult>> running = pool.submit(
                    group("m1", TestType.UNIT, "ATest"),
                    g -> {
                        started.countDown();
                        release.await();
                        return done(g);
                    });
            assertTrue(started.await(10, TimeUnit.SECONDS));

            Future<?> first = closers.submit(pool::close);
            Future<?> second = closers.submit(pool::close);
            assertThrows(TimeoutException.class, () -> first.get(500, TimeUnit.MILLISECONDS));
            assertThrows(TimeoutException.class, () -> second.get(500, TimeUnit.MILLISECONDS),
                    "a concurrent close must wait for termination instead of returning early");

            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertEquals(ExecutionState.DONE, running.get(10, TimeUnit.SECONDS).get(0).state());
        } finally {
            release.countDown();
            pool.close();
            closers.shutdownNow();
        }
    }

    @Test
    void interruptedWorkerIsRecordedAsFailure() {
        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            List<TestExecutionResult> failed = pool.submit(
                            group("m1", TestType.UNIT, "ATest"),
                            g -> {
                                throw new InterruptedException("stopped");
                            })
                    .join();

            assertEquals(1, failed.size());
            assertEquals(ExecutionState.FAILED, failed.get(0).state());
            assertTrue(failed.get(0).failureMessage().contains("InterruptedException"));
        }
    }

    @Test
    void failedResultMergeIsDeterministic() {
        try (WorkerPool pool = new WorkerPool(TWO_UNIT_WORKERS)) {
            List<TestExecutionResult> results = pool.submit(
                            group("m1", TestType.UNIT, "ATest", "BTest"),
                            g -> List.of(
                                    TestExecutionResult.failed(
                                            new TestIdentity("m1", "ATest"), 1, 1L, "zzz"),
                                    TestExecutionResult.failed(
                                            new TestIdentity("m1", "ATest"), 1, 1L, "aaa"),
                                    TestExecutionResult.failed(
                                            new TestIdentity("m1", "BTest"), 1, 1L, "aaa"),
                                    TestExecutionResult.failed(
                                            new TestIdentity("m1", "BTest"), 1, 1L, "zzz")))
                    .join();

            assertEquals("aaa", results.get(0).failureMessage());
            assertEquals("aaa", results.get(1).failureMessage());
        }
    }

    @Test
    void interruptWhileWaitingRestoresTheFlagAndAborts() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WorkerPool.GroupWorker blocking = group -> {
            started.countDown();
            release.await();
            return done(group);
        };
        WorkerPool pool = new WorkerPool(new WorkerPool.Config(1, 1, 0));

        try {
            CompletableFuture<List<TestExecutionResult>> first =
                    pool.submit(group("m1", TestType.UNIT, "ATest"), blocking);
            assertTrue(started.await(10, TimeUnit.SECONDS));

            Thread.currentThread().interrupt();
            try {
                assertThrows(
                        InterruptedException.class,
                        () -> pool.executeAll(
                                List.of(group("m2", TestType.UNIT, "BTest")), blocking));
                assertTrue(Thread.currentThread().isInterrupted(),
                        "the interrupt flag must be restored after the abort");
            } finally {
                Thread.interrupted();
            }

            release.countDown();
            first.join();
        } finally {
            release.countDown();
            pool.close();
        }
    }
}
