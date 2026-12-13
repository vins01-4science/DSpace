package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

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
 * exception or error marks the whole group FAILED with
 * {@link TestExecutionResult#NO_EXIT_CODE} instead of propagating and
 * discarding the other results.</p>
 *
 * <p>An {@link InterruptedException} restores the interrupt flag and stops the
 * remaining groups: they are left for a later dispatch instead of being run
 * with the interrupt pending.</p>
 *
 * <p>Results are returned sorted by {@link TestIdentity}, so the output is
 * deterministic for any permutation of the same wave.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class WaveExecutor implements WaveDispatcher {

    private final MavenRunnerAdapter adapter;
    private final TestRunner runner;

    public WaveExecutor(TestRunner runner) {
        this(new MavenRunnerAdapter(), runner);
    }

    public WaveExecutor(MavenRunnerAdapter adapter, TestRunner runner) {
        this.adapter = Objects.requireNonNull(adapter, "adapter must not be null");
        this.runner = Objects.requireNonNull(runner, "runner must not be null");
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
            results.addAll(executeGroup(group.getKey(), group.getValue()));
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
        }
        results.sort((left, right) ->
                TestIdentity.DETERMINISTIC_ORDER.compare(left.identity(), right.identity()));
        return List.copyOf(results);
    }

    private List<TestExecutionResult> executeGroup(
            GroupKey group, List<ExecutionCandidate> candidates) {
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
            if (throwable instanceof InterruptedException) {
                Thread.currentThread().interrupt();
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
