package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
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
 * group whose type has zero capacity is rejected at submission time.</p>
 *
 * <p>A test identity is executed at most once per pool instance: submissions
 * are deduplicated atomically by {@link TestIdentity}, also under concurrent
 * callers. Submitting a group whose candidates were all already claimed
 * returns an already completed empty future. Later groups keep adding results
 * without re-running or losing earlier ones, and {@link #results()} is a
 * deterministic snapshot sorted by {@link TestIdentity#DETERMINISTIC_ORDER}.</p>
 *
 * <p>A worker that throws is not allowed to disappear: every candidate of its
 * group is recorded as {@link ExecutionState#FAILED} with the exception detail,
 * a worker that returns {@code null} or omits a candidate gets the same
 * treatment, and results for identities outside the group are ignored. The
 * pool stays usable after a failure. {@link InterruptedException} thrown by a
 * worker is recorded as a failure and re-set on the worker thread.</p>
 *
 * <p>{@link #executeAll} waits for its futures with
 * {@link CompletableFuture#get()}, which is interruptible (unlike
 * {@link CompletableFuture#join()}): on interrupt the flag is restored and the
 * exception propagates, while already submitted groups keep running to
 * completion. {@link #close()} is idempotent and waits briefly for running
 * groups before forcing a shutdown.</p>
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

    private final Config config;
    private final ExecutorService unitExecutor;
    private final ExecutorService integrationExecutor;
    private final Set<TestIdentity> claimed = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<TestIdentity, TestExecutionResult> collected =
            new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public WorkerPool(Config config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.unitExecutor = executor(config.unitCapacity(), "unit");
        this.integrationExecutor = executor(config.integrationCapacity(), "integration");
    }

    public Config config() {
        return config;
    }

    /**
     * Submits one group. Candidates already claimed by this pool are silently
     * removed; when nothing is left the returned future is already completed
     * with an empty list.
     */
    public CompletableFuture<List<TestExecutionResult>> submit(
            ModuleExecutionGroup group, GroupWorker worker) {
        Objects.requireNonNull(group, "group must not be null");
        Objects.requireNonNull(worker, "worker must not be null");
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
            if (claimed.add(candidate.identity())) {
                fresh.add(candidate);
            }
        }
        if (fresh.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }

        ModuleExecutionGroup workGroup =
                new ModuleExecutionGroup(group.module(), group.testType(), fresh);
        CompletableFuture<List<TestExecutionResult>> future = new CompletableFuture<>();
        try {
            executor.execute(() -> runGroup(workGroup, worker, future));
        } catch (RejectedExecutionException e) {
            for (ExecutionCandidate candidate : fresh) {
                claimed.remove(candidate.identity());
            }
            future.completeExceptionally(e);
        }
        return future;
    }

    /**
     * Submits every group, waits for all of them and returns their results
     * sorted by identity. Groups submitted earlier are unaffected.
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

        List<TestExecutionResult> results = new ArrayList<>();
        try {
            for (CompletableFuture<List<TestExecutionResult>> future : futures) {
                results.addAll(future.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            throw new IllegalStateException("worker submission failed", e.getCause());
        }
        results.sort((left, right) ->
                TestIdentity.DETERMINISTIC_ORDER.compare(left.identity(), right.identity()));
        return List.copyOf(results);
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
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        shutdown(unitExecutor);
        shutdown(integrationExecutor);
        if (Boolean.TRUE.equals(IN_WORKER.get())) {
            // A worker closing its own pool cannot wait for itself.
            return;
        }
        awaitTermination(unitExecutor);
        awaitTermination(integrationExecutor);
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
        if (merged == left.state()) {
            return left;
        }
        return merged == right.state() ? right : left;
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank()
                ? throwable.getClass().getName()
                : throwable.getClass().getSimpleName() + ": " + message;
    }

    private static void shutdown(ExecutorService executor) {
        if (executor != null) {
            executor.shutdown();
        }
    }

    private static void awaitTermination(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
