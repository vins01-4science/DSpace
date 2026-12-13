package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Conservative, explainable flaky-test detection over execution history.
 *
 * <p>Only completed executions ({@link ExecutionState#DONE} and
 * {@link ExecutionState#FAILED}) carry a signal; skipped runs are ignored and
 * the input is re-ordered by execution time, so callers may pass history in any
 * order. A test is flagged only when it has both passing and failing
 * executions and either:</p>
 *
 * <ol>
 *   <li>its pass/fail sequence alternates at least
 *       {@link Config#minAlternations()} times, or</li>
 *   <li>its failure frequency reaches
 *       {@link Config#failureFrequencyThreshold()}.</li>
 * </ol>
 *
 * <p>A test that always fails is <em>not</em> flaky: it is consistently broken,
 * and flagging it would hide that. A test that always passes is not flaky
 * either. Fewer than {@link Config#minExecutions()} completed executions is
 * never enough evidence. Every verdict carries human-readable reasons.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class FlakyTestAnalyzer {

    public static final int DEFAULT_MIN_EXECUTIONS = 3;
    public static final int DEFAULT_MIN_ALTERNATIONS = 2;
    public static final double DEFAULT_FAILURE_FREQUENCY_THRESHOLD = 0.5;

    private static final Comparator<TestExecution> CHRONOLOGICAL =
            Comparator.comparing(TestExecution::executedAt)
                    .thenComparing(TestExecution::executionId);

    private final Config config;

    public FlakyTestAnalyzer() {
        this(Config.defaults());
    }

    public FlakyTestAnalyzer(Config config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    public Config config() {
        return config;
    }

    /**
     * Analyses executions of a single test. Mixed identities are rejected
     * rather than silently regrouped: callers must group by
     * {@link TestExecution#identity()} first.
     *
     * @throws IllegalArgumentException when the list contains more than one identity
     */
    public Assessment analyze(List<TestExecution> executions) {
        Objects.requireNonNull(executions, "executions must not be null");
        List<TestIdentity> identities = executions.stream()
                .map(TestExecution::identity)
                .distinct()
                .sorted()
                .toList();
        if (identities.size() > 1) {
            throw new IllegalArgumentException(
                    "analyze expects executions of a single test identity, got " + identities);
        }
        List<TestExecution> completed = executions.stream()
                .filter(TestExecution::isCompleted)
                .sorted(CHRONOLOGICAL)
                .toList();
        int total = completed.size();

        if (total < config.minExecutions()) {
            return new Assessment(false, List.of(
                    "insufficient history: " + total + " completed executions < minimum "
                            + config.minExecutions()));
        }

        int failures = (int) completed.stream().filter(TestExecution::isFailure).count();
        int passes = total - failures;
        if (failures == 0) {
            return new Assessment(false, List.of(
                    "no failures in " + total + " completed executions"));
        }
        if (passes == 0) {
            return new Assessment(false, List.of(
                    "consistently failing: all " + total
                            + " completed executions failed, which is not flakiness"));
        }

        int alternations = countAlternations(completed);
        double frequency = (double) failures / total;
        boolean alternating = alternations >= config.minAlternations();
        boolean frequent = frequency >= config.failureFrequencyThreshold();

        List<String> reasons = new ArrayList<>();
        if (alternating) {
            reasons.add("alternating outcomes: " + alternations
                    + " pass/fail changes across " + total + " completed executions (threshold "
                    + config.minAlternations() + ")");
        }
        if (frequent) {
            reasons.add("failure frequency " + format(frequency) + " >= "
                    + format(config.failureFrequencyThreshold()) + " across " + total
                    + " completed executions");
        }
        if (!alternating && !frequent) {
            reasons.add("stable enough: " + alternations + " pass/fail changes < "
                    + config.minAlternations() + " and failure frequency " + format(frequency)
                    + " < " + format(config.failureFrequencyThreshold()));
        }
        return new Assessment(alternating || frequent, reasons);
    }

    private static int countAlternations(List<TestExecution> completed) {
        int changes = 0;
        boolean previousFailed = completed.get(0).isFailure();
        for (int i = 1; i < completed.size(); i++) {
            boolean failed = completed.get(i).isFailure();
            if (failed != previousFailed) {
                changes++;
            }
            previousFailed = failed;
        }
        return changes;
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /** Thresholds of the analysis; immutable and validated. */
    public record Config(
            int minExecutions,
            int minAlternations,
            double failureFrequencyThreshold) {

        public Config {
            if (minExecutions < 2) {
                throw new IllegalArgumentException("minExecutions must be >= 2");
            }
            if (minAlternations < 1) {
                throw new IllegalArgumentException("minAlternations must be >= 1");
            }
            if (!Double.isFinite(failureFrequencyThreshold)
                    || failureFrequencyThreshold <= 0
                    || failureFrequencyThreshold > 1) {
                throw new IllegalArgumentException(
                        "failureFrequencyThreshold must be finite and within (0, 1]");
            }
        }

        public static Config defaults() {
            return new Config(
                    DEFAULT_MIN_EXECUTIONS,
                    DEFAULT_MIN_ALTERNATIONS,
                    DEFAULT_FAILURE_FREQUENCY_THRESHOLD);
        }
    }

    /** Verdict plus the explainable reasons behind it. */
    public record Assessment(boolean flaky, List<String> reasons) {

        public Assessment {
            Objects.requireNonNull(reasons, "reasons must not be null");
            reasons = List.copyOf(reasons);
        }
    }
}
