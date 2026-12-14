package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Phase 2 speculative scheduler: executes progressively produced waves without
 * waiting for the whole impact analysis to finish.
 *
 * <p>Waves are submitted as they are produced and merged monotonically through
 * {@link CandidateMerger}: the selection only grows, duplicate identities
 * collapse, and an already observed state is never downgraded. Only the
 * monotonic snapshot is retained, so memory is bounded by the number of
 * distinct identities, not by the number of submitted waves. {@link #drain()}
 * dispatches the pending candidates through a {@link WaveDispatcher}, one
 * {@code (module, test type)} group at a time. Because a group is marked
 * running before the dispatcher is invoked, a wave submitted while it runs is
 * picked up afterwards: running tests are never cancelled and completed
 * identities are never dispatched again. A fallback widens the selection with
 * the same mechanism, so completed tests are not re-run.</p>
 *
 * <p>Concurrency: {@link #drain()} is serialized by a single drain lock, so at
 * most one Maven group runs at a time even when several threads call it. A
 * concurrent caller waits interruptibly: on interrupt the flag is restored and
 * {@link InterruptedException} propagates, leaving the pending groups for a
 * later drain. A waiting caller that is not interrupted drains whatever is
 * left once it acquires the lock; this also satisfies SPEC §9 isolation, since
 * two invocations never share a module {@code target/} concurrently. A
 * re-entrant call from inside a runner callback does not nest: it returns an
 * empty list and the outer drain continues. {@link #submit} stays non-blocking
 * with respect to the drain and can feed late waves from another thread while
 * a group runs.</p>
 *
 * <p><strong>M4 decision:</strong> the drain lock is deliberately kept instead
 * of being replaced by {@link WorkerPool}. The scheduler's contract is one
 * {@code (module, test type)} group at a time (pinned by
 * {@code concurrentDrainsAreSerializedToASingleGroupAtATime}), and its
 * interrupt handling relies on that: the interrupted group is recorded as
 * FAILED and later groups stay PENDING and resumable. A pool with separate unit
 * and integration capacities would run such groups concurrently and change
 * both behaviors. Parallel and resource-aware execution is therefore
 * integrated one level below, in the {@link WaveExecutor} pool overloads;
 * remaining work is wiring a plan consumer and identifying shared IT
 * resources.</p>
 *
 * <p>All observations are kept, so {@link #failures()} exposes every failure at
 * the end. An interrupt stops dispatching further groups (the current group is
 * recorded as FAILED and later groups stay PENDING for a later drain). A
 * dispatcher {@link Error} is never recorded as a test failure: it propagates
 * to the caller so a VM error is not masked as an ordinary red test. The group
 * being dispatched is left RUNNING, since a VM error is treated as
 * unrecoverable and the scheduler is not expected to be resumed afterwards.</p>
 *
 * <p><strong>Historical ranking (M3).</strong> An optional
 * {@link RiskEnrichmentStage} enriches every submitted identity with its
 * history, risk and SPEC §5.3 priority; pending groups are then dispatched in
 * {@link RiskEnrichmentStage#PRIORITY_ORDER} (stable tests first, then higher
 * priority, then identity) instead of plain identity order. Flaky tests are
 * deprioritized but never excluded, and their reasons stay available through
 * {@link #flakyTests()}. Without a stage the scheduler keeps the identity
 * order, so the enrichment is fully injectable and deterministic.</p>
 *
 * <p><strong>Enrichment isolation.</strong> History queries run outside the
 * scheduler monitor on a copied snapshot of the candidates that need them, and
 * the results are published atomically. An enrichment is cached per identity:
 * re-submitting an unchanged candidate does not query the history store again,
 * only a changed merged candidate does. Every identity always has an
 * enrichment entry (a no-history one before the real one is published), so
 * ordering never mixes two key spaces and the comparator stays transitive. A
 * failing history source is a degradation, never a dispatch failure: the
 * identity falls back to no-history enrichment and the failure reason is
 * recorded in {@link #enrichmentDegradations()}.</p>
 *
 * <p><strong>Known ordering limit.</strong> Priority orders <em>group
 * dispatch</em>: which {@code (module, test type)} runs next. All classes of a
 * group execute in one Maven invocation, and Surefire/Failsafe govern the
 * order inside it ({@code runOrder}), so priority does not guarantee
 * class-level order within a group. {@link WaveExecutor} also sorts the
 * {@code -Dtest}/{@code -Dit.test} list alphabetically to keep the command
 * deterministic. The production plan consumer wires the stage through
 * {@code ExecuteCommand --history}.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class SpeculativeScheduler {

    private final CandidateMerger merger;
    private final WaveDispatcher dispatcher;
    private final RiskEnrichmentStage enrichmentStage;

    private final Map<TestIdentity, ScheduledCandidate> snapshot = new TreeMap<>();
    private final Map<TestIdentity, TestExecutionResult> results = new TreeMap<>();
    private final Map<TestIdentity, RiskEnrichmentStage.Enrichment> enrichments =
            new TreeMap<>();
    /** Candidate each cached enrichment was computed from; the cache key. */
    private final Map<TestIdentity, ExecutionCandidate> enrichedFrom = new TreeMap<>();
    private final Map<TestIdentity, String> degradations = new TreeMap<>();
    private final ReentrantLock drainLock = new ReentrantLock();

    private Thread drainingThread;
    private FallbackReason fallbackReason = FallbackReason.NONE;

    public SpeculativeScheduler(TestRunner runner) {
        this(new CandidateMerger(), new WaveExecutor(runner));
    }

    public SpeculativeScheduler(CandidateMerger merger, WaveDispatcher dispatcher) {
        this(merger, dispatcher, null);
    }

    /**
     * Scheduler with an optional historical ranking stage; {@code null} keeps
     * the deterministic identity order.
     */
    public SpeculativeScheduler(
            CandidateMerger merger,
            WaveDispatcher dispatcher,
            RiskEnrichmentStage enrichmentStage) {
        this.merger = Objects.requireNonNull(merger, "merger must not be null");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher must not be null");
        this.enrichmentStage = enrichmentStage;
    }

    /**
     * Accepts a progressively produced wave and merges it into the snapshot.
     *
     * <p>Merging preserves every observed state, so a later wave can add
     * candidates or metadata but can never resurrect or downgrade a completed
     * or failed identity. The wave itself is not retained: its content is
     * already folded into the monotonic snapshot.</p>
     *
     * <p>When a {@link RiskEnrichmentStage} is configured, the identities that
     * need enrichment are copied out and queried after the monitor is
     * released; a history failure degrades that identity to no-history
     * enrichment instead of aborting the submission.</p>
     */
    public void submit(ExecutionWave wave) {
        Objects.requireNonNull(wave, "wave must not be null");
        List<EnrichmentRequest> requests;
        synchronized (this) {
            List<ScheduledCandidate> merged =
                    merger.merge(new ArrayList<>(snapshot.values()), List.of(wave));
            snapshot.clear();
            for (ScheduledCandidate candidate : merged) {
                snapshot.put(candidate.identity(), candidate);
            }
            requests = enrichmentStage == null ? List.of() : enrichmentRequests(wave);
        }
        enrich(requests);
    }

    /**
     * Submits one wave and immediately drains everything that is pending.
     *
     * @throws InterruptedException when interrupted while waiting for a
     *     concurrent drain; the interrupt flag is restored
     */
    public List<TestExecutionResult> submitAndDrain(ExecutionWave wave)
            throws InterruptedException {
        submit(wave);
        return drain();
    }

    /**
     * Dispatches every pending candidate not yet running or completed, group
     * by group, and returns the results produced by this call.
     *
     * <p>Calls are serialized across threads; after each group the pending set
     * is recomputed, so waves submitted while a group was running are executed
     * in the same drain without ever touching the running group. Waiting for
     * the drain lock is interruptible: the interrupt flag is restored and the
     * {@link InterruptedException} is propagated to the caller.</p>
     *
     * @throws InterruptedException when interrupted while waiting for a
     *     concurrent drain; the interrupt flag is restored
     */
    public List<TestExecutionResult> drain() throws InterruptedException {
        try {
            drainLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        try {
            if (drainingThread == Thread.currentThread()) {
                return List.of();
            }
            drainingThread = Thread.currentThread();
            try {
                return drainLoop();
            } finally {
                drainingThread = null;
            }
        } finally {
            drainLock.unlock();
        }
    }

    /**
     * Widens the selection after a fallback decision and drains the new
     * candidates. Identities that already have a result are not executed
     * again.
     *
     * @throws InterruptedException when interrupted while waiting for a
     *     concurrent drain; the interrupt flag is restored
     */
    public List<TestExecutionResult> fallback(
            FallbackReason reason, List<ExecutionWave> wideningWaves)
            throws InterruptedException {
        Objects.requireNonNull(wideningWaves, "wideningWaves must not be null");
        if (reason == null || reason == FallbackReason.NONE) {
            throw new IllegalArgumentException("fallback requires an actual reason");
        }
        synchronized (this) {
            fallbackReason = reason;
        }
        for (ExecutionWave wave : wideningWaves) {
            submit(wave);
        }
        return drain();
    }

    /** Monotonic snapshot of every candidate seen so far, sorted by identity. */
    public synchronized List<ScheduledCandidate> snapshot() {
        return List.copyOf(snapshot.values());
    }

    /** Every recorded result, sorted by identity. */
    public synchronized List<TestExecutionResult> results() {
        return List.copyOf(results.values());
    }

    /** Every failure recorded so far, sorted by identity. */
    public synchronized List<TestExecutionResult> failures() {
        return results.values().stream()
                .filter(result -> result.state() == ExecutionState.FAILED)
                .toList();
    }

    /** Identities with a terminal result. */
    public synchronized Set<TestIdentity> completedIdentities() {
        return Collections.unmodifiableSet(new TreeSet<>(results.keySet()));
    }

    /**
     * Historical enrichment of every submitted identity, sorted by identity.
     * Empty when the scheduler has no {@link RiskEnrichmentStage}.
     */
    public synchronized List<RiskEnrichmentStage.Enrichment> enrichments() {
        return List.copyOf(enrichments.values());
    }

    /** Enrichment of one identity, if it was submitted and enriched. */
    public synchronized Optional<RiskEnrichmentStage.Enrichment> enrichment(
            TestIdentity identity) {
        Objects.requireNonNull(identity, "identity must not be null");
        return Optional.ofNullable(enrichments.get(identity));
    }

    /**
     * Identities whose history lookup failed, with the failure reason. They
     * still ran with no-history enrichment; this is diagnostic, not a
     * selection filter.
     */
    public synchronized List<EnrichmentDegradation> enrichmentDegradations() {
        return degradations.entrySet().stream()
                .map(entry -> new EnrichmentDegradation(entry.getKey(), entry.getValue()))
                .toList();
    }

    /**
     * Flaky identities with their recorded reasons, sorted by identity. They
     * are reported separately but were still dispatched: deprioritized, never
     * dropped.
     */
    public synchronized List<RiskEnrichmentStage.Enrichment> flakyTests() {
        return enrichments.values().stream()
                .filter(RiskEnrichmentStage.Enrichment::flaky)
                .toList();
    }

    /**
     * Failures of tests flagged as flaky, with their reasons. Such a failure is
     * never hidden from {@link #failures()}, but the report can attribute it to
     * instability instead of a regression, so a flaky test cannot block a PR
     * silently.
     */
    public synchronized List<RiskEnrichmentStage.Enrichment> flakyFailures() {
        return enrichments.values().stream()
                .filter(RiskEnrichmentStage.Enrichment::flaky)
                .filter(enrichment -> {
                    TestExecutionResult result = results.get(enrichment.identity());
                    return result != null && result.state() == ExecutionState.FAILED;
                })
                .toList();
    }

    public synchronized FallbackReason fallbackReason() {
        return fallbackReason;
    }

    /**
     * Collects the enrichment work of one wave. Must be called under the
     * monitor.
     *
     * <p>An identity without any enrichment gets a no-history sentinel
     * immediately, so a concurrent drain always compares entries from the same
     * key space. Real enrichment is requested only when the merged candidate
     * differs from the one the cache was computed from.</p>
     */
    private List<EnrichmentRequest> enrichmentRequests(ExecutionWave wave) {
        Set<TestIdentity> submitted = new TreeSet<>();
        for (ExecutionCandidate candidate : wave.candidates()) {
            submitted.add(candidate.identity());
        }
        List<EnrichmentRequest> requests = new ArrayList<>();
        for (TestIdentity identity : submitted) {
            ScheduledCandidate current = snapshot.get(identity);
            if (current == null) {
                continue;
            }
            ExecutionCandidate candidate = current.candidate();
            if (!enrichments.containsKey(identity)) {
                enrichments.put(identity, enrichmentStage.enrichWithoutHistory(candidate));
            }
            if (!candidate.equals(enrichedFrom.get(identity))) {
                requests.add(new EnrichmentRequest(identity, candidate));
            }
        }
        return requests;
    }

    /**
     * Queries history outside the monitor, then publishes all results in one
     * critical section. A failed query is recorded and replaced by no-history
     * enrichment; a result computed from a candidate that has since been
     * merged again is discarded (the next submission retries), never published
     * stale.
     */
    private void enrich(List<EnrichmentRequest> requests) {
        if (requests.isEmpty()) {
            return;
        }
        List<Enriched> computed = new ArrayList<>(requests.size());
        for (EnrichmentRequest request : requests) {
            RiskEnrichmentStage.Enrichment enrichment;
            String degradation = null;
            try {
                enrichment = enrichmentStage.enrich(request.candidate());
            } catch (RuntimeException failure) {
                enrichment = enrichmentStage.enrichWithoutHistory(request.candidate());
                degradation = describe(failure);
            }
            computed.add(new Enriched(
                    request.identity(), request.candidate(), enrichment, degradation));
        }
        synchronized (this) {
            for (Enriched entry : computed) {
                if (entry.degradation() != null) {
                    degradations.put(entry.identity(), entry.degradation());
                }
                ScheduledCandidate current = snapshot.get(entry.identity());
                if (current != null && current.candidate().equals(entry.candidate())) {
                    enrichments.put(entry.identity(), entry.enrichment());
                    enrichedFrom.put(entry.identity(), entry.candidate());
                }
            }
        }
    }

    private static String describe(RuntimeException failure) {
        String message = failure.getMessage();
        return message == null
                ? failure.getClass().getName()
                : failure.getClass().getSimpleName() + ": " + message;
    }

    private List<TestExecutionResult> drainLoop() {
        List<TestExecutionResult> produced = new ArrayList<>();
        while (true) {
            List<ExecutionCandidate> group;
            synchronized (this) {
                group = nextPendingGroup();
                if (group.isEmpty()) {
                    break;
                }
                for (ExecutionCandidate candidate : group) {
                    snapshot.put(
                            candidate.identity(),
                            snapshot.get(candidate.identity()).withState(ExecutionState.RUNNING));
                }
            }

            List<TestExecutionResult> groupResults;
            try {
                groupResults = dispatcher.dispatch(group);
                if (groupResults == null) {
                    groupResults = List.of();
                }
            } catch (Throwable throwable) {
                if (throwable instanceof Error error) {
                    // A VM error is never a test verdict: rethrow instead of masking it.
                    throw error;
                }
                if (throwable instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                groupResults = failedResults(group, throwable);
            }

            List<TestExecutionResult> accounted = new ArrayList<>(groupResults);
            synchronized (this) {
                for (TestExecutionResult result : groupResults) {
                    record(result);
                }
                for (ExecutionCandidate candidate : group) {
                    boolean present = groupResults.stream()
                            .anyMatch(result -> result.identity().equals(candidate.identity()));
                    if (!present) {
                        TestExecutionResult failed = TestExecutionResult.failed(
                                candidate.identity(),
                                TestExecutionResult.NO_EXIT_CODE,
                                0L,
                                "dispatcher produced no result");
                        record(failed);
                        accounted.add(failed);
                    }
                }
            }
            produced.addAll(accounted);

            if (Thread.currentThread().isInterrupted()) {
                break;
            }
        }
        return List.copyOf(produced);
    }

    private List<ExecutionCandidate> nextPendingGroup() {
        List<ScheduledCandidate> pending = snapshot.values().stream()
                .filter(candidate -> candidate.state() == ExecutionState.PENDING)
                .sorted(pendingOrder())
                .toList();
        if (pending.isEmpty()) {
            return List.of();
        }
        String module = pending.get(0).candidate().module();
        TestType testType = pending.get(0).candidate().testType();
        return pending.stream()
                .map(ScheduledCandidate::candidate)
                .filter(candidate -> candidate.module().equals(module)
                        && candidate.testType() == testType)
                .toList();
    }

    /**
     * Pending order: historical ranking when a stage is configured, identity
     * order otherwise. Every entry is compared as an {@link
     * RiskEnrichmentStage.Enrichment}, using a no-history sentinel only if one
     * is missing, so the key space never changes mid-comparison and the order
     * stays transitive.
     */
    private Comparator<ScheduledCandidate> pendingOrder() {
        if (enrichmentStage == null) {
            return ScheduledCandidate.DETERMINISTIC_ORDER;
        }
        return (left, right) -> {
            int byRanking = RiskEnrichmentStage.PRIORITY_ORDER.compare(
                    effectiveEnrichment(left), effectiveEnrichment(right));
            return byRanking != 0
                    ? byRanking
                    : ScheduledCandidate.DETERMINISTIC_ORDER.compare(left, right);
        };
    }

    private RiskEnrichmentStage.Enrichment effectiveEnrichment(ScheduledCandidate candidate) {
        RiskEnrichmentStage.Enrichment enrichment = enrichments.get(candidate.identity());
        return enrichment != null
                ? enrichment
                : enrichmentStage.enrichWithoutHistory(candidate.candidate());
    }

    private void record(TestExecutionResult result) {
        TestExecutionResult previous = results.get(result.identity());
        if (previous == null || result.state().precedence() > previous.state().precedence()) {
            results.put(result.identity(), result);
        }
        ScheduledCandidate current = snapshot.get(result.identity());
        if (current != null) {
            snapshot.put(result.identity(), current.withState(result.state()));
        }
    }

    private static List<TestExecutionResult> failedResults(
            List<ExecutionCandidate> group, Throwable throwable) {
        String message = throwable.getMessage() == null
                ? throwable.getClass().getName()
                : throwable.getClass().getSimpleName() + ": " + throwable.getMessage();
        return group.stream()
                .map(candidate -> TestExecutionResult.failed(
                        candidate.identity(),
                        TestExecutionResult.NO_EXIT_CODE,
                        0L,
                        message))
                .toList();
    }

    /** One identity to enrich, with the exact candidate it was captured from. */
    private record EnrichmentRequest(TestIdentity identity, ExecutionCandidate candidate) {
    }

    /** An enrichment result ready to publish, with its degradation if any. */
    private record Enriched(
            TestIdentity identity,
            ExecutionCandidate candidate,
            RiskEnrichmentStage.Enrichment enrichment,
            String degradation) {
    }

    /**
     * Recorded history failure for one identity.
     *
     * @param identity affected test
     * @param reason   failure description; the test ran with no-history enrichment
     */
    public record EnrichmentDegradation(TestIdentity identity, String reason) {

        public EnrichmentDegradation {
            Objects.requireNonNull(identity, "identity must not be null");
            Objects.requireNonNull(reason, "reason must not be null");
        }
    }
}
