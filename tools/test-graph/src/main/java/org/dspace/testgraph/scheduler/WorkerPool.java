package org.dspace.testgraph.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded, resource-aware worker pool for {@link ModuleExecutionGroup}s.
 *
 * <p>Work is grouped per module and test type and executed by a
 * {@link GroupWorker}. Unit and integration groups have separate capacities
 * because Surefire and Failsafe have different footprints (the integration
 * capacity normally stays at one: integration tests share the DSpace test
 * database). This stream implements each capacity as a dedicated executor, so
 * the sum of the two capacities must fit in the configured worker limit; a
 * group whose type has zero capacity is rejected at submission time.
 * {@link WaveExecutor} validates a whole wave against these capacities before
 * submitting anything, so a partially executed wave is never discarded.</p>
 *
 * <p>A test identity is executed at most once per pool instance: submissions
 * are deduplicated atomically by {@link TestIdentity}, also under concurrent
 * callers. A group whose candidates are all already in flight does not return
 * an empty future: it waits for the running group and then reports the same
 * results (or the same failure), so a duplicate caller never loses an outcome.
 * Later groups keep adding results without re-running or losing earlier ones,
 * and {@link #results()} is a deterministic snapshot sorted by
 * {@link TestIdentity#DETERMINISTIC_ORDER}.</p>
 *
 * <p>A worker that throws an ordinary exception is not allowed to disappear:
 * every candidate of its group is recorded as {@link ExecutionState#FAILED}
 * with the exception detail, a worker that returns {@code null} or omits a
 * candidate gets the same treatment, and results for identities outside the
 * group are ignored. The pool stays usable after a failure.
 * {@link InterruptedException} thrown by a worker is recorded as a failure and
 * re-set on the worker thread. An {@link Error} is not a result: it is rethrown
 * and its group future completes exceptionally, so a VM error is never masked
 * as a red test.</p>
 *
 * <p>{@link #executeAll} waits for its futures with
 * {@link CompletableFuture#get()}, which is interruptible (unlike
 * {@link CompletableFuture#join()}): on interrupt the flag is restored and the
 * exception propagates, while already submitted groups keep running to
 * completion. {@link #close()} is idempotent and every caller (not just the
 * first) waits for termination, except a worker closing its own pool. When the
 * shutdown timeout expires, queued groups are drained and their futures are
 * completed with {@link ExecutionState#FAILED} results instead of being lost,
 * and running workers are interrupted.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class WorkerPool implements AutoCloseable {

    /** Worker limit and the per-type split of it. */
    public record Config(int maxWorkers, int unitCapacity, int integrationCapacity) {

        public Config {
            if (maxWorkers < 1) {
                throw new IllegalArgumentException("maxWorkers must be >= 1");
            }
            if (unitCapacity < 0) {
                throw new IllegalArgumentException("unitCapacity must be >= 0");
            }
            if (integrationCapacity < 0) {
                throw new IllegalArgumentException("integrationCapacity must be >= 0");
            }
            if (unitCapacity + integrationCapacity < 1) {
                throw new IllegalArgumentException("at least one worker capacity must be positive");
            }
            if (unitCapacity + integrationCapacity > maxWorkers) {
                throw new IllegalArgumentException(
                        "unitCapacity + integrationCapacity must not exceed maxWorkers");
            }
        }
    }

    /** Executes one module group and reports its results. */
    @FunctionalInterface
    public interface GroupWorker {
        List<TestExecutionResult> execute(ModuleExecutionGroup group) throws Exception;
    }

    private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;
    private static final ThreadLocal<Boolean> IN_WORKER = new ThreadLocal<>();
    private static final Comparator<TestExecutionResult> RESULT_ORDER =
            Comparator.comparingInt((TestExecutionResult result) -> result.state().precedence())
                    .thenComparing(
                            TestExecutionResult::failureMessage,
                            Comparator.nullsFirst(Comparator.naturalOrder()))
                    .thenComparingInt(TestExecutionResult::exitCode)
                    .thenComparingLong(TestExecutionResult::durationMs);

    private final Config config;
    private final ExecutorService unitExecutor;
    private final ExecutorService integrationExecutor;
    private final Set<TestIdentity> claimed = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<TestIdentity, CompletableFuture<List<TestExecutionResult>>>
            inFlight = new ConcurrentHashMap<>();
    private final ConcurrentMap<TestIdentity, TestExecutionResult> collected =
            new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object submissionLock = new Object();
    private final long shutdownTimeoutNanos;

    public WorkerPool(Config config) {
        this(config, Duration.ofSeconds(SHUTDOWN_TIMEOUT_SECONDS));
    }

    WorkerPool(Config config, Duration shutdownTimeout) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(shutdownTimeout, "shutdownTimeout must not be null");
        if (shutdownTimeout.isNegative()) {
            throw new IllegalArgumentException("shutdownTimeout must not be negative");
        }
        long timeoutNanos;
        try {
            timeoutNanos = shutdownTimeout.toNanos();
        } catch (ArithmeticException e) {
            timeoutNanos = Long.MAX_VALUE;
        }
        this.shutdownTimeoutNanos = timeoutNanos;
        this.unitExecutor = executor(config.unitCapacity(), "unit");
        this.integrationExecutor = executor(config.integrationCapacity(), "integration");
    }

    public Config config() {
        return config;
    }

    /**
     * Submits one group. Candidates already claimed by this pool are removed;
     * when something is left the group runs, otherwise the returned future
     * waits for the in-flight group and reports its outcome. The returned
     * future never completes empty for an already running identity.
     */
    public CompletableFuture<List<TestExecutionResult>> submit(
            ModuleExecutionGroup group, GroupWorker worker) {
        Objects.requireNonNull(group, "group must not be null");
        Objects.requireNonNull(worker, "worker must not be null");

        CompletableFuture<List<TestExecutionResult>> own = null;
        List<CompletableFuture<List<TestExecutionResult>>> awaited = new ArrayList<>();
        List<TestIdentity> duplicates = new ArrayList<>();

        synchronized (submissionLock) {
            if (closed.get()) {
                throw new IllegalStateException("worker pool is closed");
            }
            ExecutorService executor = executorFor(group.testType());
            if (executor == null) {
                throw new IllegalArgumentException(
                        "no worker capacity configured for " + group.testType());
            }

            List<ExecutionCandidate> fresh = new ArrayList<>();
            for (ExecutionCandidate candidate : group.candidates()) {
                TestIdentity identity = candidate.identity();
                if (claimed.add(identity)) {
                    fresh.add(candidate);
                } else {
                    duplicates.add(identity);
                    CompletableFuture<List<TestExecutionResult>> existing = inFlight.get(identity);
                    if (existing != null) {
                        awaited.add(existing);
                    }
                }
            }

            if (!fresh.isEmpty()) {
                CompletableFuture<List<TestExecutionResult>> future = new CompletableFuture<>();
                own = future;
                ModuleExecutionGroup workGroup =
                        new ModuleExecutionGroup(group.module(), group.testType(), fresh);
                List<TestIdentity> registered = workGroup.identities();
                for (TestIdentity identity : registered) {
                    inFlight.put(identity, future);
                }
                future.whenComplete((ignored, failure) -> {
                    for (TestIdentity identity : registered) {
                        inFlight.remove(identity, future);
                    }
                });
                try {
                    executor.execute(new GroupTask(workGroup, worker, future));
                } catch (RejectedExecutionException e) {
                    for (TestIdentity identity : registered) {
                        claimed.remove(identity);
                        inFlight.remove(identity, future);
                    }
                    future.completeExceptionally(e);
                }
            }
        }

        if (duplicates.isEmpty()) {
            return own;
        }
        return combine(own, awaited, duplicates);
    }

    /**
     * Submits every group, waits for all of them and returns their results
     * sorted by identity (one result per identity). Groups submitted earlier
     * are unaffected.
     *
     * @throws InterruptedException when the calling thread is interrupted while
     *     waiting; the flag is restored and submitted groups keep running
     */
    public List<TestExecutionResult> executeAll(
            List<ModuleExecutionGroup> groups, GroupWorker worker) throws InterruptedException {
        Objects.requireNonNull(groups, "groups must not be null");
        Objects.requireNonNull(worker, "worker must not be null");

        List<CompletableFuture<List<TestExecutionResult>>> futures = new ArrayList<>(groups.size());
        for (ModuleExecutionGroup group : groups) {
            futures.add(submit(group, worker));
        }

        Map<TestIdentity, TestExecutionResult> merged =
                new TreeMap<>(TestIdentity.DETERMINISTIC_ORDER);
        try {
            for (CompletableFuture<List<TestExecutionResult>> future : futures) {
                for (TestExecutionResult result : future.get()) {
                    merged.merge(result.identity(), result, WorkerPool::mergeResults);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            rethrowVmError(e);
            throw new IllegalStateException("worker submission failed", e.getCause());
        }
        return List.copyOf(merged.values());
    }

    /** Deterministic snapshot of every result collected so far. */
    public List<TestExecutionResult> results() {
        List<TestExecutionResult> snapshot = new ArrayList<>(collected.values());
        snapshot.sort((left, right) ->
                TestIdentity.DETERMINISTIC_ORDER.compare(left.identity(), right.identity()));
        return List.copyOf(snapshot);
    }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            shutdown(unitExecutor);
            shutdown(integrationExecutor);
        }
        if (Boolean.TRUE.equals(IN_WORKER.get())) {
            // A worker closing its own pool cannot wait for itself; queued
            // groups still run because shutdown() lets them drain.
            return;
        }
        awaitAndForceShutdown(unitExecutor);
        awaitAndForceShutdown(integrationExecutor);
    }

    private void awaitAndForceShutdown(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        try {
            if (!executor.awaitTermination(shutdownTimeoutNanos, TimeUnit.NANOSECONDS)) {
                abandonQueued(executor.shutdownNow());
            }
        } catch (InterruptedException e) {
            abandonQueued(executor.shutdownNow());
            Thread.currentThread().interrupt();
        }
    }

    private static void abandonQueued(List<Runnable> queued) {
        for (Runnable runnable : queued) {
            if (runnable instanceof GroupTask task) {
                task.abandon();
            }
        }
    }

    private CompletableFuture<List<TestExecutionResult>> combine(
            CompletableFuture<List<TestExecutionResult>> own,
            List<CompletableFuture<List<TestExecutionResult>>> awaited,
            List<TestIdentity> duplicates) {
        List<CompletableFuture<?>> all = new ArrayList<>(awaited.size() + 1);
        if (own != null) {
            all.add(own);
        }
        all.addAll(awaited);
        if (all.isEmpty()) {
            return CompletableFuture.completedFuture(duplicateResults(duplicates));
        }
        return CompletableFuture.allOf(all.toArray(new CompletableFuture<?>[0]))
                .thenApply(ignored -> {
                    List<TestExecutionResult> merged = new ArrayList<>();
                    if (own != null) {
                        merged.addAll(own.join());
                    }
                    merged.addAll(duplicateResults(duplicates));
                    merged.sort(RESULT_ORDER);
                    return List.copyOf(merged);
                });
    }

    private List<TestExecutionResult> duplicateResults(List<TestIdentity> duplicates) {
        List<TestExecutionResult> results = new ArrayList<>(duplicates.size());
        for (TestIdentity identity : duplicates) {
            TestExecutionResult result = collected.get(identity);
            if (result != null) {
                results.add(result);
            }
        }
        return results;
    }

    /** One queued group, kept addressable so a forced shutdown can abandon it. */
    private final class GroupTask implements Runnable {

        private final ModuleExecutionGroup group;
        private final GroupWorker worker;
        private final CompletableFuture<List<TestExecutionResult>> future;
        private final AtomicBoolean started = new AtomicBoolean();

        private GroupTask(
                ModuleExecutionGroup group,
                GroupWorker worker,
                CompletableFuture<List<TestExecutionResult>> future) {
            this.group = group;
            this.worker = worker;
            this.future = future;
        }

        @Override
        public void run() {
            if (!started.compareAndSet(false, true)) {
                return;
            }
            runGroup(group, worker, future);
        }

        /** Completes the future of a group that will never start. */
        private void abandon() {
            if (!started.compareAndSet(false, true)) {
                return;
            }
            List<TestExecutionResult> results = new ArrayList<>(group.candidates().size());
            for (ExecutionCandidate candidate : group.candidates()) {
                TestExecutionResult failed = TestExecutionResult.failed(
                        candidate.identity(),
                        TestExecutionResult.NO_EXIT_CODE,
                        0L,
                        "worker pool closed before the group started");
                collected.merge(candidate.identity(), failed, WorkerPool::mergeResults);
                results.add(failed);
            }
            future.complete(List.copyOf(results));
        }
    }

    private void runGroup(
            ModuleExecutionGroup group,
            GroupWorker worker,
            CompletableFuture<List<TestExecutionResult>> future) {
        IN_WORKER.set(Boolean.TRUE);
        try {
            future.complete(executeGroup(group, worker));
        } catch (Throwable throwable) {
            future.completeExceptionally(throwable);
        } finally {
            IN_WORKER.remove();
        }
    }

    private List<TestExecutionResult> executeGroup(
            ModuleExecutionGroup group, GroupWorker worker) {
        Set<TestIdentity> groupIdentities = new LinkedHashSet<>(group.identities());
        Map<TestIdentity, TestExecutionResult> observed = new TreeMap<>(
                TestIdentity.DETERMINISTIC_ORDER);
        String failureMessage = null;

        try {
            List<TestExecutionResult> raw = worker.execute(group);
            if (raw == null) {
                failureMessage = "worker returned no results";
            } else {
                for (TestExecutionResult result : raw) {
                    if (result == null || !groupIdentities.contains(result.identity())) {
                        continue;
                    }
                    observed.merge(result.identity(), result, WorkerPool::mergeResults);
                }
            }
        } catch (Throwable throwable) {
            if (throwable instanceof Error error) {
                // A VM error is completed exceptionally, never reported as a result.
                throw error;
            }
            if (throwable instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            failureMessage = describe(throwable);
        }

        List<TestExecutionResult> results = new ArrayList<>(group.candidates().size());
        for (ExecutionCandidate candidate : group.candidates()) {
            TestExecutionResult result = observed.get(candidate.identity());
            if (result == null) {
                result = TestExecutionResult.failed(
                        candidate.identity(),
                        TestExecutionResult.NO_EXIT_CODE,
                        0L,
                        failureMessage != null
                                ? failureMessage
                                : "worker returned no result for " + candidate.testClass());
            }
            collected.merge(candidate.identity(), result, WorkerPool::mergeResults);
            results.add(result);
        }
        return List.copyOf(results);
    }

    private ExecutorService executorFor(TestType type) {
        return type == TestType.UNIT ? unitExecutor : integrationExecutor;
    }

    private static ExecutorService executor(int capacity, String type) {
        if (capacity == 0) {
            return null;
        }
        return Executors.newFixedThreadPool(capacity, threadFactory(type));
    }

    private static ThreadFactory threadFactory(String type) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(
                    runnable, "testgraph-worker-" + type + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static TestExecutionResult mergeResults(
            TestExecutionResult left, TestExecutionResult right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        ExecutionState merged = left.state().merge(right.state());
        if (merged == left.state() && merged != right.state()) {
            return left;
        }
        if (merged == right.state() && merged != left.state()) {
            return right;
        }
        // Same resulting state from both observations: keep a deterministic
        // representative instead of depending on the merge order.
        return RESULT_ORDER.compare(left, right) <= 0 ? left : right;
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank()
                ? throwable.getClass().getName()
                : throwable.getClass().getSimpleName() + ": " + message;
    }

    /**
     * Rethrows a VM error hidden anywhere in a future's completion chain, so an
     * {@link Error} thrown by a worker is never masked as an ordinary failure.
     * Ordinary failures are left to the caller.
     */
    static void rethrowVmError(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof Error error) {
                throw error;
            }
            boolean wrapped = current instanceof ExecutionException
                    || current instanceof CompletionException;
            current = wrapped ? current.getCause() : null;
        }
    }

    private static void shutdown(ExecutorService executor) {
        if (executor != null) {
            executor.shutdown();
        }
    }
}
