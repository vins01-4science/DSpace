package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Deterministic resource-isolation tests for {@link WaveExecutor} with
 * integration groups: latches and spin-waits on
 * {@link ResourceLockManager#queuedThreads(ResourceDescriptor)} only, no
 * sleeps. Two IT groups that share a resource must never overlap; groups with
 * disjoint resources must overlap.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class WaveExecutorResourceIsolationTest {

    private static final long TIMEOUT_SECONDS = 10;

    @TempDir
    Path repositoryRoot;

    private static ExecutionWave itWave(String... modules) {
        List<ExecutionCandidate> candidates = new ArrayList<>();
        for (String module : modules) {
            candidates.add(new ExecutionCandidate(
                    module,
                    "org.dspace." + module.replace('-', '.') + ".SomeIT",
                    TestType.INTEGRATION,
                    ImpactReason.DIRECT_CHANGE,
                    10L));
        }
        return new ExecutionWave(1, candidates);
    }

    private static List<TestExecutionResult> doneFor(TestExecutionTask task) {
        return task.identities().stream()
                .map(identity -> TestExecutionResult.done(identity, 1L))
                .toList();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "latch timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void awaitQueued(ResourceLockManager locks, ResourceDescriptor resource) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (locks.queuedThreads(resource) == 0) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                        "no group ever blocked on " + resource.displayName());
            }
            Thread.onSpinWait();
        }
    }

    @RepeatedTest(5)
    @Timeout(TIMEOUT_SECONDS + 5)
    void twoIntegrationGroupsSharingAResourceNeverOverlap() throws Exception {
        // Integration capacity 2: the pool is allowed to run both groups at
        // once, so only the resource lock can serialize them.
        WorkerPool.Config config = new WorkerPool.Config(2, 0, 2);
        ResourceLockManager locks = new ResourceLockManager();
        ResourceDescriptor shared = ResourceDescriptor.databaseSchema("shared-it-db");

        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger observedByHolder = new AtomicInteger(-1);
        AtomicBoolean holderSeen = new AtomicBoolean();
        CountDownLatch holderReady = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        CountDownLatch secondRan = new CountDownLatch(1);
        Map<String, long[]> intervals = new ConcurrentHashMap<>();

        ResourceResolver resolver = group -> Set.of(shared);
        TestRunner runner = task -> {
            String module = task.identity().module();
            long start = System.nanoTime();
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                if (holderSeen.compareAndSet(false, true)) {
                    // The holder stays alive until the other group is really
                    // queued on the lock, so a missing lock would show up as
                    // maxActive == 2 instead of silently passing.
                    awaitQueued(locks, shared);
                    observedByHolder.set(maxActive.get());
                    holderReady.countDown();
                    await(releaseHolder);
                } else {
                    secondRan.countDown();
                }
                return doneFor(task);
            } finally {
                active.decrementAndGet();
                intervals.put(module, new long[] {start, System.nanoTime()});
            }
        };

        ExecutorService dispatcher = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "wave-dispatcher");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<List<TestExecutionResult>> outcome = dispatcher.submit(
                    () -> new WaveExecutor(runner, config, locks, resolver)
                            .execute(itWave("m1", "m2")));

            await(holderReady);
            assertEquals(1, observedByHolder.get(),
                    "the shared resource must admit one integration group at a time");
            assertEquals(1, secondRan.getCount(),
                    "the second group must still be blocked on the resource");

            releaseHolder.countDown();
            List<TestExecutionResult> results = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertEquals(2, results.size());
            assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
            assertEquals(1, maxActive.get(), "two groups sharing a resource must never overlap");
            assertEquals(0, secondRan.getCount());
            long[] first = intervals.get("m1");
            long[] second = intervals.get("m2");
            assertTrue(first[1] <= second[0] || second[1] <= first[0],
                    "the recorded execution intervals must not overlap");
        } finally {
            releaseHolder.countDown();
            dispatcher.shutdownNow();
        }
    }

    @RepeatedTest(5)
    @Timeout(TIMEOUT_SECONDS + 5)
    void integrationGroupsWithDisjointResourcesOverlap() throws Exception {
        WorkerPool.Config config = new WorkerPool.Config(2, 0, 2);
        ResourceLockManager locks = new ResourceLockManager();
        CyclicBarrier bothRunning = new CyclicBarrier(2);

        // Distinct database and target resources per module: nothing to
        // serialize, so both groups must be running at the same time.
        ResourceResolver resolver = group -> Set.of(
                ResourceDescriptor.databaseSchema("it-" + group.module()),
                ResourceDescriptor.filesystemPath(Path.of("target", group.module())));
        TestRunner runner = task -> {
            try {
                bothRunning.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                throw new IllegalStateException("groups did not overlap", e);
            }
            return doneFor(task);
        };

        List<TestExecutionResult> results =
                new WaveExecutor(runner, config, locks, resolver).execute(itWave("m1", "m2"));

        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
    }

    @RepeatedTest(5)
    @Timeout(TIMEOUT_SECONDS + 5)
    void unitAndIntegrationGroupsOfTheSameModuleNeverShareTheTarget() throws Exception {
        // One UT and one IT group of the same module, on separate executors:
        // both Maven processes write the same target/ and purge each other's
        // reports, so the target directory must be exclusive across types.
        WorkerPool.Config config = new WorkerPool.Config(2, 1, 1);
        ResourceLockManager locks = new ResourceLockManager();
        DSpaceIntegrationResourceResolver resolver =
                DSpaceIntegrationResourceResolver.forRepositoryRoot(repositoryRoot);
        ResourceDescriptor target =
                ResourceDescriptor.filesystemPath(resolver.targetDirectory("m1"));

        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger observedByHolder = new AtomicInteger(-1);
        AtomicBoolean holderSeen = new AtomicBoolean();
        CountDownLatch holderReady = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);

        TestRunner runner = task -> {
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                if (holderSeen.compareAndSet(false, true)) {
                    // Hold until the other test type is queued on the target:
                    // without the shared resource both run at the same time.
                    awaitQueued(locks, target);
                    observedByHolder.set(maxActive.get());
                    holderReady.countDown();
                    await(releaseHolder);
                }
                return doneFor(task);
            } finally {
                active.decrementAndGet();
            }
        };

        ExecutionWave mixed = new ExecutionWave(1, List.of(
                new ExecutionCandidate(
                        "m1", "org.dspace.a.ATest", TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE, 10L),
                new ExecutionCandidate(
                        "m1", "org.dspace.a.AIT", TestType.INTEGRATION,
                        ImpactReason.DIRECT_CHANGE, 10L)));

        ExecutorService dispatcher = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "mixed-wave-dispatcher");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<List<TestExecutionResult>> outcome = dispatcher.submit(
                    () -> new WaveExecutor(runner, config, locks, resolver).execute(mixed));

            await(holderReady);
            assertEquals(1, observedByHolder.get(),
                    "unit and integration groups of one module must not share target/");
            releaseHolder.countDown();

            List<TestExecutionResult> results = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(2, results.size());
            assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
            assertEquals(1, maxActive.get());
        } finally {
            releaseHolder.countDown();
            dispatcher.shutdownNow();
        }
    }
}
