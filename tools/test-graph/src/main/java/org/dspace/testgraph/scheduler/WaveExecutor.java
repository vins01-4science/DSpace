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
 * required by SPEC §4.4. The group verdict is projected onto every identity of
 * the group; a failed invocation marks the whole group
 * {@link ExecutionState#FAILED}, which is conservative but never loses a
 * failure. A runner exception or error becomes a FAILED result with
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
 * <p><strong>Known M2 limitation (OPEN-FINDINGS MF-09):</strong> the command
 * exit code is the only verdict. {@link MavenRunnerAdapter} passes
 * {@code -Dsurefire.failIfNoSpecifiedTests=false} (and the Failsafe
 * equivalent), so a renamed or never-run selected class still exits 0. With a
 * real runner that maps exit 0 to {@link ExecutionState#DONE}, every member of
 * the group would be reported DONE even though the class did not execute. Until
 * per-class Surefire/Failsafe report parsing exists, a group success must not be
 * read as proof that each member ran.</p>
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
        TestIdentity representative = candidates.get(0).identity();

        if (command.isEmpty()) {
            return candidates.stream()
                    .map(candidate -> TestExecutionResult.skipped(candidate.identity(), 0L))
                    .toList();
        }

        TestExecutionTask task = new TestExecutionTask(representative, command);
        TestExecutionResult verdict;
        try {
            verdict = runner.run(task);
            if (verdict == null) {
                verdict = TestExecutionResult.failed(
                        representative,
                        TestExecutionResult.NO_EXIT_CODE,
                        0L,
                        "runner returned no verdict");
            }
        } catch (Throwable throwable) {
            if (throwable instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            verdict = TestExecutionResult.failed(
                    representative,
                    TestExecutionResult.NO_EXIT_CODE,
                    0L,
                    describe(throwable));
        }

        List<TestExecutionResult> results = new ArrayList<>(candidates.size());
        for (ExecutionCandidate candidate : candidates) {
            results.add(new TestExecutionResult(
                    candidate.identity(),
                    verdict.state(),
                    verdict.exitCode(),
                    verdict.durationMs(),
                    verdict.failureMessage()));
        }
        return results;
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
