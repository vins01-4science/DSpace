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
 * IT-collision validation suite for AC08 / PLAN M4 DoD: integration groups that
 * share resources must never execute concurrently.
 *
 * <p>Each scenario drives {@link WaveExecutor} with a worker pool whose
 * integration capacity equals the number of groups, so the pool alone cannot
 * serialize anything: only the {@link ResourceLockManager} and the
 * {@link ResourceResolver} under test can. The runner records real execution
 * intervals; coordination uses latches and spin-waits on
 * {@link ResourceLockManager#queuedThreads(ResourceDescriptor)}, never sleeps.
 * With the production resolver every IT group shares the external services, so
 * all intervals must be disjoint. With the shared services removed only the
 * per-module database and target resources remain, so different modules must
 * overlap - which proves the first scenario is not serialized by accident.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class IntegrationResourceCollisionTest {

    private static final int GROUPS = 4;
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

    private static String[] modules() {
        String[] modules = new String[GROUPS];
        for (int i = 0; i < GROUPS; i++) {
            modules[i] = "module-" + (i + 1);
        }
        return modules;
    }

    private static ModuleExecutionGroup itGroup(String module) {
        return new ModuleExecutionGroup(
                module,
                TestType.INTEGRATION,
                List.of(new ExecutionCandidate(
                        module,
                        "org.dspace." + module.replace('-', '.') + ".SomeIT",
                        TestType.INTEGRATION,
                        ImpactReason.DIRECT_CHANGE,
                        10L)));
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

    /** Spins (with a deadline) until {@code expected} threads are queued on the resource. */
    private static void awaitQueued(
            ResourceLockManager locks, ResourceDescriptor resource, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (locks.queuedThreads(resource) < expected) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                        "expected " + expected + " groups queued on " + resource.displayName()
                                + ", got " + locks.queuedThreads(resource));
            }
            Thread.onSpinWait();
        }
    }

    @RepeatedTest(3)
    @Timeout(TIMEOUT_SECONDS * 3)
    void integrationGroupsSharingProductionResourcesNeverOverlap() throws Exception {
        WorkerPool.Config config = new WorkerPool.Config(GROUPS, 0, GROUPS);
        ResourceLockManager locks = new ResourceLockManager();
        DSpaceIntegrationResourceResolver resolver =
                DSpaceIntegrationResourceResolver.forRepositoryRoot(repositoryRoot);

        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger observedByHolder = new AtomicInteger(-1);
        AtomicBoolean holderSeen = new AtomicBoolean();
        CountDownLatch holderReady = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        Map<String, long[]> intervals = new ConcurrentHashMap<>();
        Map<String, Path> targets = new ConcurrentHashMap<>();

        // First resource every integration group contends for, in acquisition
        // order: computed from the resolver output, not from the Kind enum
        // declaration order.
        String[] moduleNames = modules();
        Set<ResourceDescriptor> firstResources = resolver.resolve(itGroup(moduleNames[0]));
        Set<ResourceDescriptor> secondResources = resolver.resolve(itGroup(moduleNames[1]));
        ResourceDescriptor firstContended = firstResources.stream()
                .filter(secondResources::contains)
                .sorted()
                .findFirst()
                .orElseThrow();

        TestRunner runner = task -> {
            String module = task.identity().module();
            targets.put(module, resolver.targetDirectory(module));
            long start = System.nanoTime();
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                if (holderSeen.compareAndSet(false, true)) {
                    // Keep the holder alive until every other group is queued
                    // on the first contended resource: a missing lock would
                    // show up as maxActive > 1 instead of a fast pass.
                    awaitQueued(locks, firstContended, GROUPS - 1);
                    observedByHolder.set(maxActive.get());
                    holderReady.countDown();
                    await(releaseHolder);
                }
                return doneFor(task);
            } finally {
                active.decrementAndGet();
                intervals.put(module, new long[] {start, System.nanoTime()});
            }
        };

        ExecutorService dispatcher = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "collision-dispatcher");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<List<TestExecutionResult>> outcome = dispatcher.submit(
                    () -> new WaveExecutor(runner, config, locks, resolver)
                            .execute(itWave(modules())));

            await(holderReady);
            assertEquals(1, observedByHolder.get(),
                    "one integration group at a time with the production resource model");
            releaseHolder.countDown();

            List<TestExecutionResult> results = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(GROUPS, results.size());
            assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
            assertEquals(1, maxActive.get(), "shared resources must never be held twice");

            List<String> names = List.of(modules());
            for (int left = 0; left < names.size(); left++) {
                for (int right = left + 1; right < names.size(); right++) {
                    long[] first = intervals.get(names.get(left));
                    long[] second = intervals.get(names.get(right));
                    assertTrue(first[1] <= second[0] || second[1] <= first[0],
                            "overlapping intervals for " + names.get(left) + " and "
                                    + names.get(right));
                }
            }
            assertEquals(GROUPS, targets.values().stream().distinct().count(),
                    "every module has its own target directory");
        } finally {
            releaseHolder.countDown();
            dispatcher.shutdownNow();
        }
    }

    @RepeatedTest(3)
    @Timeout(TIMEOUT_SECONDS + 5)
    void moduleOnlyResourcesAllowDifferentModulesToOverlap() throws Exception {
        // No shared external service: only database and target are exclusive,
        // and they are per module, so all groups must run concurrently.
        WorkerPool.Config config = new WorkerPool.Config(GROUPS, 0, GROUPS);
        ResourceLockManager locks = new ResourceLockManager();
        DSpaceIntegrationResourceResolver resolver =
                DSpaceIntegrationResourceResolver.of(repositoryRoot, Set.of());
        CyclicBarrier allRunning = new CyclicBarrier(GROUPS);
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();

        TestRunner runner = task -> {
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                allRunning.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                throw new IllegalStateException("groups did not overlap", e);
            } finally {
                active.decrementAndGet();
            }
            return doneFor(task);
        };

        List<TestExecutionResult> results =
                new WaveExecutor(runner, config, locks, resolver).execute(itWave(modules()));

        assertEquals(GROUPS, results.size());
        assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
        assertEquals(GROUPS, maxActive.get(),
                "per-module resources must not serialize different modules");
    }
}
