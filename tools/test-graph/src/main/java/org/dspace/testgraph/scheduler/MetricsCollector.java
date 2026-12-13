package org.dspace.testgraph.scheduler;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure aggregation of M5 metrics from an {@link ExecutionPlan} and the
 * terminal {@link TestExecutionResult}s of its execution.
 *
 * <p>The collector performs no IO and holds no state: every method is a pure
 * function of its arguments.</p>
 *
 * <p><strong>Counts.</strong> {@code selectedTests} is the number of distinct
 * {@link TestIdentity}s in the plan (a test listed in two waves counts once).
 * {@code executedTests} is the number of result rows, all of which are
 * terminal by construction of {@link TestExecutionResult}; {@code skippedTests}
 * is the subset in {@link ExecutionState#SKIPPED}. Callers that retry a test
 * must pass only the final result per identity, otherwise the retry counts as
 * a second execution.</p>
 *
 * <p><strong>Durations</strong> are milliseconds. A result with
 * {@code durationMs == 0} is treated as unmeasured and priced with the
 * optional historical duration for its identity; a measured duration always
 * wins over history. {@code firstFeedbackDuration} is the effective duration
 * of the first result in the supplied list, which callers provide in
 * completion order (results carry no timestamps).</p>
 *
 * <p><strong>Coverage.</strong> {@code mappingCoverage} and
 * {@code selectionPercentage} are {@code selected / total} and
 * {@code 100 * selected / total}. Without an explicit universe the total is
 * the plan selection itself, so coverage is 1 (nothing is known to be
 * missing); callers that know the full-suite size pass it explicitly.</p>
 *
 * <p><strong>Ground truth</strong> (optional) drives
 * {@code precision = TP / (TP + FP)},
 * {@code recall = TP / (TP + FN)} and
 * {@code regressionEscapeRate = FN / (TP + FN)}: the share of real failures
 * the selective run missed. A zero denominator yields 0 for precision and
 * escape rate, and 1 for recall (no failure exists to be missed). Without
 * ground truth all three are reported as 0, meaning "not evaluated".</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class MetricsCollector {

    /**
     * Confusion counts of a selective run against the full-suite reference.
     *
     * @param truePositives  selected tests that failed in the full suite
     * @param falsePositives selected tests that passed in the full suite
     * @param falseNegatives unselected tests that failed in the full suite
     */
    public record GroundTruth(int truePositives, int falsePositives, int falseNegatives) {

        public GroundTruth {
            if (truePositives < 0 || falsePositives < 0 || falseNegatives < 0) {
                throw new IllegalArgumentException("ground-truth counts must be >= 0");
            }
        }

        /** Number of real failures observed by the full suite. */
        public int failures() {
            return truePositives + falseNegatives;
        }

        /** {@code TP / (TP + FP)}, or 0 when nothing was selected as failing. */
        public double precision() {
            int denominator = truePositives + falsePositives;
            return denominator == 0 ? 0.0 : (double) truePositives / denominator;
        }

        /** {@code TP / (TP + FN)}, or 1 when there was no failure to miss. */
        public double recall() {
            int denominator = truePositives + falseNegatives;
            return denominator == 0 ? 1.0 : (double) truePositives / denominator;
        }

        /** {@code FN / (TP + FN)}, or 0 when there was no failure. */
        public double regressionEscapeRate() {
            int denominator = truePositives + falseNegatives;
            return denominator == 0 ? 0.0 : (double) falseNegatives / denominator;
        }
    }

    /**
     * Collects a report without historical durations, ground truth or an
     * explicit test universe.
     */
    public MetricsReport collect(ExecutionPlan plan, List<TestExecutionResult> results) {
        return collect(plan, results, Map.of(), null);
    }

    /**
     * Collects a report with historical durations for unmeasured results.
     */
    public MetricsReport collect(
            ExecutionPlan plan,
            List<TestExecutionResult> results,
            Map<TestIdentity, Long> historicalDurations) {
        return collect(plan, results, historicalDurations, null);
    }

    /**
     * Collects a report with historical durations and optional ground truth.
     */
    public MetricsReport collect(
            ExecutionPlan plan,
            List<TestExecutionResult> results,
            Map<TestIdentity, Long> historicalDurations,
            GroundTruth groundTruth) {
        int selectedTests = selectedIdentities(plan).size();
        return collect(plan, results, historicalDurations, groundTruth, selectedTests);
    }

    /**
     * Collects a report against an explicit universe of known tests.
     *
     * @param plan                 the execution plan
     * @param results              terminal results of the selective run
     * @param historicalDurations  optional per-identity durations in ms
     * @param groundTruth          optional confusion counts, may be null
     * @param totalTestUniverse    size of the full test universe, {@code >= selectedTests}
     * @return the aggregated metrics report
     * @throws IllegalArgumentException when an argument is null or invalid
     */
    public MetricsReport collect(
            ExecutionPlan plan,
            List<TestExecutionResult> results,
            Map<TestIdentity, Long> historicalDurations,
            GroundTruth groundTruth,
            int totalTestUniverse) {
        if (plan == null) {
            throw new IllegalArgumentException("plan must not be null");
        }
        if (results == null) {
            throw new IllegalArgumentException("results must not be null");
        }
        if (historicalDurations == null) {
            throw new IllegalArgumentException("historicalDurations must not be null");
        }
        Set<TestIdentity> selected = selectedIdentities(plan);
        if (totalTestUniverse < selected.size()) {
            throw new IllegalArgumentException(
                    "totalTestUniverse must be >= selected tests (" + selected.size() + ")");
        }
        validateDurations(historicalDurations);
        for (TestExecutionResult result : results) {
            if (result == null) {
                throw new IllegalArgumentException("results must not contain null elements");
            }
        }

        int executedTests = results.size();
        int skippedTests = 0;
        long executionDuration = 0;
        long firstFeedbackDuration = 0;
        for (int i = 0; i < results.size(); i++) {
            TestExecutionResult result = results.get(i);
            if (result.state() == ExecutionState.SKIPPED) {
                skippedTests++;
            }
            long effectiveDuration = effectiveDuration(result, historicalDurations);
            executionDuration += effectiveDuration;
            if (i == 0) {
                firstFeedbackDuration = effectiveDuration;
            }
        }
        double averageTestDuration = executedTests == 0
                ? 0.0
                : (double) executionDuration / executedTests;
        double fallbackRate = plan.fallbackReason() == null
                || plan.fallbackReason() == FallbackReason.NONE ? 0.0 : 1.0;
        double mappingCoverage = totalTestUniverse == 0
                ? 0.0
                : (double) selected.size() / totalTestUniverse;

        return MetricsReport.builder()
                .totalTests(totalTestUniverse)
                .selectedTests(selected.size())
                .executedTests(executedTests)
                .skippedTests(skippedTests)
                .executionDuration(executionDuration)
                .firstFeedbackDuration(firstFeedbackDuration)
                .fallbackRate(fallbackRate)
                .mappingCoverage(mappingCoverage)
                .precision(groundTruth == null ? 0.0 : groundTruth.precision())
                .recall(groundTruth == null ? 0.0 : groundTruth.recall())
                .selectionPercentage(100.0 * mappingCoverage)
                .averageTestDuration(averageTestDuration)
                .regressionEscapeRate(groundTruth == null ? 0.0 : groundTruth.regressionEscapeRate())
                .build();
    }

    private static long effectiveDuration(
            TestExecutionResult result, Map<TestIdentity, Long> historicalDurations) {
        if (result.durationMs() > 0) {
            return result.durationMs();
        }
        return historicalDurations.getOrDefault(result.identity(), 0L);
    }

    private static void validateDurations(Map<TestIdentity, Long> historicalDurations) {
        for (Map.Entry<TestIdentity, Long> entry : historicalDurations.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                throw new IllegalArgumentException(
                        "historicalDurations must not contain null keys or values");
            }
            if (entry.getValue() < 0) {
                throw new IllegalArgumentException("historical durations must be >= 0");
            }
        }
    }

    private static Set<TestIdentity> selectedIdentities(ExecutionPlan plan) {
        if (plan == null) {
            throw new IllegalArgumentException("plan must not be null");
        }
        Set<TestIdentity> identities = new LinkedHashSet<>();
        for (ExecutionWave wave : plan.waves()) {
            for (ExecutionCandidate candidate : wave.candidates()) {
                identities.add(candidate.identity());
            }
        }
        return identities;
    }
}
