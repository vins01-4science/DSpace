package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic concurrency tests for the M4 integration of {@link WaveExecutor}
 * with {@link WorkerPool}, {@link ResourceLockManager} and
 * {@link ResourceResolver}. Coordination uses latches and barriers only, with
 * bounded awaits; the concurrency-sensitive cases run ten times.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class WaveExecutorParallelTest {

    private static final long TIMEOUT_SECONDS = 10;

    private static ExecutionCandidate candidate(String module, String testClass, TestType type) {
        return new ExecutionCandidate(module, testClass, type, ImpactReason.DIRECT_CHANGE, 10L);
    }

    private static ExecutionWave wave(ExecutionCandidate... candidates) {
        return new ExecutionWave(1, List.of(candidates));
    }

    private static ExecutionWave twoUnitGroups() {
        return wave(
                candidate("m1", "org.dspace.a.ATest", TestType.UNIT),
                candidate("m2", "org.dspace.b.BTest", TestType.UNIT));
    }

    private static List<TestExecutionResult> doneFor(TestExecutionTask task) {
        return task.identities().stream()
                .map(identity -> TestExecutionResult.done(identity, 1L))
                .toList();
    }

    @RepeatedTest(10)
    void poolDispatchRunsUnrelatedGroupsConcurrently() {
        WorkerPool.Config config = new WorkerPool.Config(2, 2, 0);
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        TestRunner runner = task -> {
            // Both groups must be running at the same time to pass the barrier;
            // a serialized execution times out and turns this into a failure.
            bothRunning.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return doneFor(task);
        };

        List<TestExecutionResult> results =
                new WaveExecutor(runner, config).execute(twoUnitGroups());

        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
    }

    @RepeatedTest(10)
    void groupsSharingAnExclusiveResourceAreSerialized() throws Exception {
        WorkerPool.Config config = new WorkerPool.Config(2, 2, 0);
        ResourceLockManager locks = new ResourceLockManager();
        ResourceDescriptor shared = ResourceDescriptor.databaseSchema("shared-db");

        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch firstHolding = new CountDownLatch(1);
        CountDownLatch secondResolved = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondRan = new CountDownLatch(1);

        ResourceResolver resolver = group -> {
            if (group.module().equals("m2")) {
                try {
                    // Only attempt the shared resource while m1 holds it.
                    if (!firstHolding.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("m1 never acquired the resource");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                secondResolved.countDown();
            }
            return Set.of(shared);
        };
        TestRunner runner = task -> {
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                if (task.identity().module().equals("m1")) {
                    firstHolding.countDown();
                    assertTrue(secondResolved.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                            "m2 must have resolved its resources");
                    assertTrue(releaseFirst.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } else {
                    secondRan.countDown();
                }
            } finally {
                active.decrementAndGet();
            }
            return doneFor(task);
        };

        WaveExecutor executor = new WaveExecutor(runner, config, locks, resolver);
        ExecutorService dispatcher = Executors.newSingleThreadExecutor();
        try {
            Future<List<TestExecutionResult>> outcome =
                    dispatcher.submit(() -> executor.execute(twoUnitGroups()));

            assertTrue(secondResolved.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(1, maxActive.get(),
                    "the shared resource must admit one group at a time");
            assertEquals(1, secondRan.getCount(),
                    "the second group must still be blocked on the resource");

            releaseFirst.countDown();
            List<TestExecutionResult> results = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(2, results.size());
            assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
            assertEquals(1, maxActive.get());
        } finally {
            releaseFirst.countDown();
            dispatcher.shutdownNow();
        }
    }

    @RepeatedTest(10)
    @Timeout(TIMEOUT_SECONDS + 5)
    void aFailedGroupReleasesItsResourcesForTheNextGroup() throws Exception {
        WorkerPool.Config config = new WorkerPool.Config(2, 2, 0);
        ResourceLockManager locks = new ResourceLockManager();
        ResourceDescriptor shared = ResourceDescriptor.fixedPort(8080);
        CountDownLatch firstHolding = new CountDownLatch(1);
        CountDownLatch secondResolved = new CountDownLatch(1);
        AtomicBoolean secondRan = new AtomicBoolean();

        TestRunner runner = task -> {
            if (task.identity().module().equals("m1")) {
                firstHolding.countDown();
                // Fail only once the second group is really blocked on the
                // resource m1 holds: a group that fails before acquiring the
                // lock would not prove the release happens on the failure path.
                awaitQueued(locks, shared, secondResolved);
                throw new IllegalStateException("boom");
            }
            secondRan.set(true);
            return doneFor(task);
        };
        ResourceResolver resolver = group -> {
            if (group.module().equals("m2")) {
                try {
                    // Do not race m1 for the lock: m2 only tries to acquire it
                    // after m1 already holds it.
                    if (!firstHolding.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("m1 never acquired the resource");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                secondResolved.countDown();
            }
            return Set.of(shared);
        };

        // The dispatcher is a daemon thread: if a failed group ever leaked its
        // lock, the bounded get below fails the test instead of hanging it.
        ExecutorService dispatcher = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "wave-dispatcher");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<List<TestExecutionResult>> outcome = dispatcher.submit(
                    () -> new WaveExecutor(runner, config, locks, resolver)
                            .execute(twoUnitGroups()));
            List<TestExecutionResult> results = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertTrue(secondRan.get(), "m2 must run after m1 released the shared resource");
            assertEquals(2, results.size());
            TestExecutionResult failed = results.stream()
                    .filter(result -> result.identity().module().equals("m1"))
                    .findFirst()
                    .orElseThrow();
            TestExecutionResult done = results.stream()
                    .filter(result -> result.identity().module().equals("m2"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(ExecutionState.FAILED, failed.state());
            assertEquals(ExecutionState.DONE, done.state(),
                    "m2 must run after m1 released the shared resource");
        } finally {
            dispatcher.shutdownNow();
        }
    }

    /**
     * Waits until the group resolved the shared resource and its thread is
     * queued on the lock, so the caller is known to hold it at that point.
     */
    private static void awaitQueued(
            ResourceLockManager locks, ResourceDescriptor resource, CountDownLatch resolved) {
        try {
            assertTrue(resolved.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "the second group must reach the shared resource");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (locks.queuedThreads(resource) == 0) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                        "the second group never blocked on the shared resource");
            }
            Thread.onSpinWait();
        }
    }

    @RepeatedTest(10)
    void poolDispatchKeepsDeterministicOrderAndDeduplicatesIdentities() {
        WorkerPool.Config config = new WorkerPool.Config(2, 2, 0);
        ConcurrentHashMap<String, AtomicInteger> executions = new ConcurrentHashMap<>();
        TestRunner runner = task -> {
            for (TestIdentity identity : task.identities()) {
                executions.computeIfAbsent(identity.testClass(), ignored -> new AtomicInteger())
                        .incrementAndGet();
            }
            return doneFor(task);
        };
        ExecutionCandidate first = candidate("m1", "org.dspace.a.ATest", TestType.UNIT);
        ExecutionCandidate second = candidate("m2", "org.dspace.b.BTest", TestType.UNIT);

        WaveExecutor forward = new WaveExecutor(runner, config);
        WaveExecutor backward = new WaveExecutor(runner, config);
        List<TestExecutionResult> forwardResults = forward.execute(wave(first, second, first));
        assertEquals(1, executions.get("org.dspace.a.ATest").get(),
                "a duplicate identity must execute once");
        assertEquals(1, executions.get("org.dspace.b.BTest").get());
        executions.clear();
        List<TestExecutionResult> backwardResults = backward.execute(wave(second, first, second));

        assertEquals(forwardResults, backwardResults);
        assertEquals(
                List.of(new TestIdentity("m1", "org.dspace.a.ATest"),
                        new TestIdentity("m2", "org.dspace.b.BTest")),
                forwardResults.stream().map(TestExecutionResult::identity).toList());
        assertEquals(1, executions.get("org.dspace.a.ATest").get(),
                "a duplicate identity must execute once");
        assertEquals(1, executions.get("org.dspace.b.BTest").get());
    }

    @RepeatedTest(10)
    void poolDispatchPropagatesFailuresPerIdentity() {
        WorkerPool.Config config = new WorkerPool.Config(2, 2, 0);
        TestRunner runner = task -> task.identities().stream()
                .map(identity -> identity.module().equals("m1")
                        ? TestExecutionResult.failed(identity, 1, 0L, "m1 failed")
                        : TestExecutionResult.done(identity, 0L))
                .toList();

        List<TestExecutionResult> results =
                new WaveExecutor(runner, config).execute(twoUnitGroups());

        assertEquals(2, results.size());
        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertEquals("m1 failed", results.get(0).failureMessage());
        assertEquals(ExecutionState.DONE, results.get(1).state());
    }

    @Test
    void poolDispatchPropagatesVmErrorsInsteadOfConvertingThemToFailedResults() {
        WorkerPool.Config config = new WorkerPool.Config(1, 1, 0);
        TestRunner runner = task -> {
            throw new AssertionError("worker exploded");
        };

        AssertionError thrown = assertThrows(
                AssertionError.class,
                () -> new WaveExecutor(runner, config).execute(
                        wave(candidate("m1", "org.dspace.a.ATest", TestType.UNIT))));

        assertEquals("worker exploded", thrown.getMessage());
    }

    @Test
    void poolDispatchKeepsOrdinaryExceptionsAsFailedResults() {
        WorkerPool.Config config = new WorkerPool.Config(1, 1, 0);
        TestRunner runner = task -> {
            throw new IllegalStateException("worker exception");
        };

        List<TestExecutionResult> results = new WaveExecutor(runner, config).execute(
                wave(candidate("m1", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, results.size());
        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("worker exception"));
    }

    @Test
    void poolDispatchInterruptStopsNewSubmissionsAndRestoresTheFlag() {
        WorkerPool.Config config = new WorkerPool.Config(1, 1, 0);
        CountDownLatch secondRan = new CountDownLatch(1);
        TestRunner runner = task -> {
            if (task.identity().module().equals("m2")) {
                secondRan.countDown();
                return doneFor(task);
            }
            throw new InterruptedException("stopped");
        };

        try {
            List<TestExecutionResult> results =
                    new WaveExecutor(runner, config).execute(twoUnitGroups());

            assertTrue(Thread.currentThread().isInterrupted(),
                    "the interrupt flag must be restored on the caller");
            assertEquals(1, results.size());
            assertEquals(ExecutionState.FAILED, results.get(0).state());
            assertEquals(1, secondRan.getCount(),
                    "no group may be submitted after the interrupt");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aWaveNeedingAZeroCapacityTypeIsRejectedBeforeAnyGroupRuns() {
        WorkerPool.Config config = new WorkerPool.Config(1, 1, 0);
        AtomicInteger executions = new AtomicInteger();
        TestRunner runner = task -> {
            executions.incrementAndGet();
            return doneFor(task);
        };

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> new WaveExecutor(runner, config).execute(wave(
                        candidate("m1", "org.dspace.a.ATest", TestType.UNIT),
                        candidate("m1", "org.dspace.a.AIT", TestType.INTEGRATION))));

        assertTrue(error.getMessage().contains("INTEGRATION"), error.getMessage());
        assertEquals(0, executions.get(),
                "a group that already ran must never be discarded by a later submission failure");
    }

    @RepeatedTest(10)
    void interruptWithAFullWindowKeepsTheAlreadySubmittedGroupsResults() {
        WorkerPool.Config config = new WorkerPool.Config(2, 2, 0);
        CountDownLatch firstThrew = new CountDownLatch(1);
        CountDownLatch secondRan = new CountDownLatch(1);
        TestRunner runner = task -> {
            if (task.identity().module().equals("m1")) {
                firstThrew.countDown();
                throw new InterruptedException("stopped");
            }
            try {
                assertTrue(firstThrew.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
            secondRan.countDown();
            return doneFor(task);
        };

        try {
            List<TestExecutionResult> results =
                    new WaveExecutor(runner, config).execute(twoUnitGroups());

            assertTrue(Thread.currentThread().isInterrupted(),
                    "the interrupt flag must be restored on the caller");
            assertEquals(0, secondRan.getCount(),
                    "the group submitted before the interrupt must still run");
            assertEquals(2, results.size(), "no submitted group may lose its result");
            assertEquals(ExecutionState.FAILED, results.get(0).state());
            assertEquals(ExecutionState.DONE, results.get(1).state());
        } finally {
            Thread.interrupted();
        }
    }

    @RepeatedTest(10)
    void aMixedWaveRunsUnitAndIntegrationGroupsOnTheirOwnCapacities() {
        WorkerPool.Config config = new WorkerPool.Config(2, 1, 1);
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        Set<TestType> started = ConcurrentHashMap.newKeySet();
        TestRunner runner = task -> {
            started.add(task.testType());
            // Reaching the barrier needs one unit and one integration worker
            // at the same time: a single shared capacity times out.
            bothRunning.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return doneFor(task);
        };

        List<TestExecutionResult> results = new WaveExecutor(runner, config).execute(wave(
                candidate("m1", "org.dspace.a.ATest", TestType.UNIT),
                candidate("m1", "org.dspace.a.AIT", TestType.INTEGRATION)));

        assertEquals(Set.of(TestType.UNIT, TestType.INTEGRATION), started);
        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
    }

    @Test
    void resourceLockingRequiresAWorkerPool() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new WaveExecutor(
                        new FakeTestRunner(),
                        null,
                        new ResourceLockManager(),
                        ResourceResolver.none()));
    }

    @Test
    void lockManagerAndResolverMustBeProvidedTogether() {
        WorkerPool.Config config = new WorkerPool.Config(1, 1, 0);
        assertThrows(
                IllegalArgumentException.class,
                () -> new WaveExecutor(new FakeTestRunner(), config, new ResourceLockManager(), null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WaveExecutor(new FakeTestRunner(), config, null, ResourceResolver.none()));
    }

    @Test
    void aResolverReturningNullFailsTheGroupConservatively() {
        WorkerPool.Config config = new WorkerPool.Config(1, 1, 0);
        WaveExecutor executor = new WaveExecutor(
                new FakeTestRunner(),
                config,
                new ResourceLockManager(),
                group -> null);

        List<TestExecutionResult> results = executor.execute(wave(
                candidate("m1", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, results.size());
        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertFalse(results.get(0).failureMessage().isBlank());
    }
}
