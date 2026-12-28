package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Executes one wave through an injected {@link TestRunner}.
 *
 * <p>Candidates are deduplicated by {@link TestIdentity} (metadata is merged
 * conservatively) and grouped by {@code (module, test type)}: one Maven command
 * per group is produced by {@link MavenRunnerAdapter} and executed exactly
 * once. UT and IT therefore stay separate ({@code test} vs {@code verify}), as
 * required by SPEC §4.4. The task handed to the runner carries the full group
 * membership, and the runner returns one verdict per selected identity
 * (OPEN-FINDINGS MF-09). A missing verdict for a selected identity is turned
 * into {@link ExecutionState#FAILED}, never into a green result; a runner
 * exception marks the whole group FAILED with
 * {@link TestExecutionResult#NO_EXIT_CODE} instead of propagating and
 * discarding the other results. An {@link Error} (a VM error such as
 * {@link OutOfMemoryError} or {@link StackOverflowError}) is never masked as a
 * test failure: both dispatch paths rethrow it to the caller. The sequential
 * path stops at the failing group; the pool path unwraps it from the group
 * future, rethrows it and closes the pool with its bounded shutdown, so the
 * results of the aborted wave are not returned.</p>
 *
 * <p>An {@link InterruptedException} restores the interrupt flag and stops the
 * remaining groups: they are left for a later dispatch instead of being run
 * with the interrupt pending.</p>
 *
 * <p>Results are returned sorted by {@link TestIdentity}, so the output is
 * deterministic for any permutation of the same wave. For the same reason the
 * {@code -Dtest}/{@code -Dit.test} list inside one Maven command is sorted
 * alphabetically: the caller's selection order (for example a priority order
 * from {@link SpeculativeScheduler}) decides <em>which group</em> runs first,
 * not the class order inside a group. Surefire/Failsafe govern that order
 * through their {@code runOrder} setting; a {@code -Dtest} list is not an
 * execution-order contract (SPEC §4.4).</p>
 *
 * <p><strong>Parallel dispatch (M4):</strong> a constructor overload accepting a
 * {@link WorkerPool.Config} dispatches the groups through a {@link WorkerPool}
 * with separate UNIT and INTEGRATION capacities instead of running them one by
 * one. Submission is bounded by the pool capacity, results are still sorted by
 * identity, and a worker exception is still reported as FAILED results rather
 * than losing the other groups. A wave that needs a test type with zero
 * configured capacity is rejected with {@link IllegalArgumentException}
 * before any group is submitted, so the
 * failure is atomic and no executed group's result is ever discarded. A further
 * overload injects a {@link ResourceLockManager} and a
 * {@link ResourceResolver}: the worker acquires the group's exclusive resources
 * before running it, so groups sharing a resource serialize while unrelated
 * groups run in parallel. The original constructors keep the sequential
 * behavior, including its interrupt semantics (an interrupt stops dispatching
 * the remaining groups); in pool mode an interrupt stops new submissions, the
 * flag is restored on the caller, and groups already submitted run to
 * completion, as documented by {@link WorkerPool}. Interrupt bookkeeping is
 * per group: a group only clears an interrupt it turned into a FAILED result
 * itself and never touches an unrelated interrupt of the pooled thread.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class WaveExecutor implements WaveDispatcher {

    private final MavenRunnerAdapter adapter;
    private final TestRunner runner;
    private final WorkerPool.Config poolConfig;
    private final ResourceLockManager resourceLocks;
    private final ResourceResolver resourceResolver;

    public WaveExecutor(TestRunner runner) {
        this(new MavenRunnerAdapter(), runner);
    }

    public WaveExecutor(MavenRunnerAdapter adapter, TestRunner runner) {
        this(adapter, runner, null, null, null);
    }

    /** Dispatches the groups through a worker pool with the given capacities. */
    public WaveExecutor(TestRunner runner, WorkerPool.Config poolConfig) {
        this(new MavenRunnerAdapter(), runner, poolConfig, null, null);
    }

    /** Dispatches the groups through a worker pool with the given capacities. */
    public WaveExecutor(
            MavenRunnerAdapter adapter, TestRunner runner, WorkerPool.Config poolConfig) {
        this(adapter, runner, poolConfig, null, null);
    }

    /**
     * Dispatches through a worker pool and serializes groups that share an
     * exclusive resource.
     */
    public WaveExecutor(
            TestRunner runner,
            WorkerPool.Config poolConfig,
            ResourceLockManager resourceLocks,
            ResourceResolver resourceResolver) {
        this(new MavenRunnerAdapter(), runner, poolConfig, resourceLocks, resourceResolver);
    }

    /**
     * Dispatches through a worker pool and serializes groups that share an
     * exclusive resource. The lock manager and the resolver are optional but
     * must be provided together.
     */
    public WaveExecutor(
            MavenRunnerAdapter adapter,
            TestRunner runner,
            WorkerPool.Config poolConfig,
            ResourceLockManager resourceLocks,
            ResourceResolver resourceResolver) {
        this.adapter = Objects.requireNonNull(adapter, "adapter must not be null");
        this.runner = Objects.requireNonNull(runner, "runner must not be null");
        if ((resourceLocks == null) != (resourceResolver == null)) {
            throw new IllegalArgumentException(
                    "resourceLocks and resourceResolver must be provided together");
        }
        if (resourceLocks != null && poolConfig == null) {
            throw new IllegalArgumentException(
                    "resource locking requires a worker pool configuration");
        }
        this.poolConfig = poolConfig;
        this.resourceLocks = resourceLocks;
        this.resourceResolver = resourceResolver;
    }

    /**
     * Executes every candidate of the wave and returns one result per
     * deduplicated identity.
     */
    public List<TestExecutionResult> execute(ExecutionWave wave) {
        Objects.requireNonNull(wave, "wave must not be null");
        return dispatch(wave.candidates());
    }

    /**
     * Executes every candidate and returns one result per deduplicated
     * identity. This overload carries no wave id, so the scheduler cannot
     * collide with ids of submitted waves.
     */
    @Override
    public List<TestExecutionResult> dispatch(List<ExecutionCandidate> candidates) {
        Objects.requireNonNull(candidates, "candidates must not be null");
        return poolConfig == null
                ? dispatchSequentially(candidates)
                : dispatchThroughPool(candidates);
    }

    private List<TestExecutionResult> dispatchSequentially(
            List<ExecutionCandidate> candidates) {
        Map<TestIdentity, ExecutionCandidate> deduplicated =
                new TreeMap<>(TestIdentity.DETERMINISTIC_ORDER);
        for (ExecutionCandidate candidate : candidates) {
            Objects.requireNonNull(candidate, "candidates must not contain null elements");
            deduplicated.merge(
                    candidate.identity(),
                    candidate,
                    ExecutionCandidate::mergeMetadata);
        }

        Map<GroupKey, List<ExecutionCandidate>> groups = new TreeMap<>();
        for (ExecutionCandidate candidate : deduplicated.values()) {
            groups.computeIfAbsent(
                    new GroupKey(candidate.module(), candidate.testType()),
                    key -> new ArrayList<>())
                    .add(candidate);
        }

        List<TestExecutionResult> results = new ArrayList<>();
        for (Map.Entry<GroupKey, List<ExecutionCandidate>> group : groups.entrySet()) {
            results.addAll(executeGroup(group.getKey(), group.getValue(), null));
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
        }
        results.sort((left, right) ->
                TestIdentity.DETERMINISTIC_ORDER.compare(left.identity(), right.identity()));
        return List.copyOf(results);
    }

    /**
     * Submits groups to a bounded worker pool. The wave is validated against
     * the configured capacities first: a group whose test type has zero
     * capacity rejects the whole wave before anything runs, so a group that
     * already executed can never be discarded by a later submission failure.
     * At most one pool capacity worth of groups is in flight, so an interrupt
     * stops submitting new groups instead of queueing the whole wave; futures
     * already submitted are still awaited (they cannot be un-submitted) before
     * the interrupt flag is restored on the caller. Each group carries its own
     * interrupt flag, so one group can never clear the interrupt of another
     * group's worker thread.
     */
    private List<TestExecutionResult> dispatchThroughPool(
            List<ExecutionCandidate> candidates) {
        List<ModuleExecutionGroup> groups = ModuleExecutionGroup.groupAll(candidates);
        if (groups.isEmpty()) {
            return List.of();
        }
        validateCapacities(groups);

        int window = poolConfig.unitCapacity() + poolConfig.integrationCapacity();
        boolean interrupted = false;
        List<TestExecutionResult> results = new ArrayList<>();

        try (WorkerPool pool = new WorkerPool(poolConfig)) {
            List<Submitted> inFlight = new ArrayList<>();
            int next = 0;
            while (true) {
                while (!interrupted && next < groups.size() && inFlight.size() < window) {
                    ModuleExecutionGroup group = groups.get(next++);
                    // One flag per group: a later group must never clear the
                    // interrupt of an unrelated group's worker thread.
                    AtomicBoolean groupInterrupted = new AtomicBoolean();
                    inFlight.add(new Submitted(
                            group,
                            groupInterrupted,
                            pool.submit(group,
                                    submitted -> executePooledGroup(submitted, groupInterrupted))));
                }
                if (inFlight.isEmpty()) {
                    break;
                }
                Submitted current = inFlight.remove(0);
                if (interrupted) {
                    results.addAll(await(current));
                    continue;
                }
                try {
                    results.addAll(current.future().get());
                } catch (InterruptedException e) {
                    interrupted = true;
                    results.addAll(await(current));
                } catch (ExecutionException e) {
                    WorkerPool.rethrowVmError(e);
                    results.addAll(failedGroup(
                            current.group().identities(), describe(e.getCause())));
                } catch (CancellationException e) {
                    results.addAll(failedGroup(
                            current.group().identities(), "group was cancelled"));
                }
                if (current.interrupted().get()) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        results.sort((left, right) ->
                TestIdentity.DETERMINISTIC_ORDER.compare(left.identity(), right.identity()));
        return List.copyOf(results);
    }

    /**
     * Refuses a wave that needs a test type with zero worker capacity before
     * anything is submitted: {@link WorkerPool#submit} would reject that group
     * later, after other groups of the wave already ran, and their results
     * would be lost. Rejecting the whole wave up front keeps the failure
     * atomic.
     */
    private void validateCapacities(List<ModuleExecutionGroup> groups) {
        for (ModuleExecutionGroup group : groups) {
            int capacity = group.testType() == TestType.UNIT
                    ? poolConfig.unitCapacity()
                    : poolConfig.integrationCapacity();
            if (capacity == 0) {
                throw new IllegalArgumentException(
                        "no worker capacity configured for " + group.testType()
                                + " (module " + group.module() + ")");
            }
        }
    }

    /**
     * Awaits one already-submitted group without reacting to the caller's
     * interrupt flag: the group cannot be un-submitted, so its outcome is
     * collected instead of being lost.
     */
    private static List<TestExecutionResult> await(Submitted submitted) {
        try {
            return submitted.future().join();
        } catch (CompletionException e) {
            WorkerPool.rethrowVmError(e);
            return failedGroup(
                    submitted.group().identities(), describe(e.getCause()));
        } catch (CancellationException e) {
            return failedGroup(submitted.group().identities(), "group was cancelled");
        }
    }

    /**
     * Runs one group on a pool worker, holding its exclusive resources for the
     * whole execution when resource locking is configured.
     */
    private List<TestExecutionResult> executePooledGroup(
            ModuleExecutionGroup group, AtomicBoolean workerInterrupted) {
        ResourceLockManager.ResourceLock resources = null;
        try {
            resources = acquireResources(group);
            return executeGroup(
                    new GroupKey(group.module(), group.testType()),
                    group.candidates(),
                    workerInterrupted);
        } catch (InterruptedException e) {
            workerInterrupted.set(true);
            // The interrupt was consumed into a FAILED result and this group's
            // flag: clearing it keeps the pooled thread usable for queued work.
            Thread.interrupted();
            return failedGroup(group.identities(), describe(e));
        } catch (RuntimeException e) {
            return failedGroup(group.identities(), describe(e));
        } finally {
            if (workerInterrupted.get()) {
                // The interrupt was already turned into a FAILED result and
                // signalled to the caller: do not poison the pooled thread.
                Thread.interrupted();
            }
            if (resources != null) {
                resources.close();
            }
        }
    }

    private ResourceLockManager.ResourceLock acquireResources(ModuleExecutionGroup group)
            throws InterruptedException {
        if (resourceLocks == null) {
            return null;
        }
        Set<ResourceDescriptor> resources = Objects.requireNonNull(
                resourceResolver.resolve(group),
                "resource resolver must not return null");
        if (resources.isEmpty()) {
            return null;
        }
        return resourceLocks.acquire(resources.toArray(new ResourceDescriptor[0]));
    }

    private record Submitted(
            ModuleExecutionGroup group,
            AtomicBoolean interrupted,
            CompletableFuture<List<TestExecutionResult>> future) {
    }

    private List<TestExecutionResult> executeGroup(
            GroupKey group,
            List<ExecutionCandidate> candidates,
            AtomicBoolean workerInterrupted) {
        List<String> testClasses = candidates.stream()
                .map(ExecutionCandidate::testClass)
                .distinct()
                .sorted()
                .toList();
        List<String> command = adapter.buildCommand(group.module(), group.testType(), testClasses);
        List<TestIdentity> identities = candidates.stream()
                .map(ExecutionCandidate::identity)
                .toList();

        if (command.isEmpty()) {
            return identities.stream()
                    .map(identity -> TestExecutionResult.skipped(identity, 0L))
                    .toList();
        }

        TestExecutionTask task = new TestExecutionTask(identities, group.testType(), command);
        try {
            return normalize(identities, runner.run(task));
        } catch (Throwable throwable) {
            if (throwable instanceof Error error) {
                // A VM error is never a test verdict: rethrow instead of masking it.
                throw error;
            }
            if (throwable instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                if (workerInterrupted != null) {
                    workerInterrupted.set(true);
                }
            }
            return failedGroup(identities, describe(throwable));
        }
    }

    /**
     * Keeps exactly one verdict per selected identity. Verdicts for foreign
     * identities are ignored and a selected identity the runner did not
     * account for becomes FAILED: a missing verdict is never a success.
     * Duplicate verdicts are merged by {@link ExecutionState} precedence, so a
     * failure is never masked by an earlier DONE.
     */
    private static List<TestExecutionResult> normalize(
            List<TestIdentity> identities, List<TestExecutionResult> verdicts) {
        Map<TestIdentity, TestExecutionResult> byIdentity = new TreeMap<>(
                TestIdentity.DETERMINISTIC_ORDER);
        if (verdicts != null) {
            for (TestExecutionResult verdict : verdicts) {
                if (verdict != null && identities.contains(verdict.identity())) {
                    byIdentity.merge(
                            verdict.identity(), verdict, WaveExecutor::higherPrecedence);
                }
            }
        }

        List<TestExecutionResult> results = new ArrayList<>(identities.size());
        for (TestIdentity identity : identities) {
            TestExecutionResult verdict = byIdentity.get(identity);
            if (verdict == null) {
                verdict = TestExecutionResult.failed(
                        identity,
                        TestExecutionResult.NO_EXIT_CODE,
                        0L,
                        "runner returned no verdict for " + identity.testClass());
            }
            results.add(verdict);
        }
        return results;
    }

    private static TestExecutionResult higherPrecedence(
            TestExecutionResult existing, TestExecutionResult incoming) {
        return incoming.state().precedence() > existing.state().precedence()
                ? incoming
                : existing;
    }

    private static List<TestExecutionResult> failedGroup(
            List<TestIdentity> identities, String message) {
        return identities.stream()
                .map(identity -> TestExecutionResult.failed(
                        identity,
                        TestExecutionResult.NO_EXIT_CODE,
                        0L,
                        message))
                .toList();
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank()
                ? throwable.getClass().getName()
                : throwable.getClass().getSimpleName() + ": " + message;
    }

    private record GroupKey(String module, TestType testType) implements Comparable<GroupKey> {

        @Override
        public int compareTo(GroupKey other) {
            int byModule = module.compareTo(other.module);
            return byModule != 0 ? byModule : testType.compareTo(other.testType);
        }
    }
}
