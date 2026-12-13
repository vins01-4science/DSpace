package org.dspace.testgraph.scheduler;

import java.util.Objects;

/**
 * Configurable risk score for a selected test (SPEC §5.2, PLAN M3).
 *
 * <p>The score is the weighted average of {@link RiskInputs}, so it stays in
 * {@code [0, 1]} for any valid {@link RiskWeights}. Historical signals come
 * from {@link TestHistory}: H distinguishes the latest outcome from the
 * long-run failure rate F, so the two are not the same signal counted twice.</p>
 *
 * <p>Risk scoring only ranks tests; it never filters. In particular, missing
 * history uses conservative defaults ({@value #DEFAULT_HISTORICAL_RISK} for H
 * and {@value #DEFAULT_FAILURE_FREQUENCY} for F) instead of zero, so an
 * impacted test with no history is not pushed below known-clean tests and is
 * never excluded.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class RiskScorer {

    public static final RiskWeights DEFAULT_WEIGHTS = RiskWeights.DEFAULT;

    /** H when no history exists: assume average risk rather than zero. */
    public static final double DEFAULT_HISTORICAL_RISK = 0.5;

    /** F when no history exists: assume average risk rather than zero. */
    public static final double DEFAULT_FAILURE_FREQUENCY = 0.5;

    private final RiskWeights weights;

    public RiskScorer() {
        this(DEFAULT_WEIGHTS);
    }

    public RiskScorer(RiskWeights weights) {
        this.weights = Objects.requireNonNull(weights, "weights must not be null");
    }

    public RiskWeights weights() {
        return weights;
    }

    /** Weighted average of the (already clamped) inputs, in {@code [0, 1]}. */
    public double score(RiskInputs inputs) {
        Objects.requireNonNull(inputs, "inputs must not be null");
        double weighted = weights.directImpact() * inputs.directImpact()
                + weights.indirectImpact() * inputs.indirectImpact()
                + weights.historicalRisk() * inputs.historicalRisk()
                + weights.serviceCriticality() * inputs.serviceCriticality()
                + weights.failureFrequency() * inputs.failureFrequency();
        return weighted / weights.total();
    }

    /**
     * Builds the inputs for one test, deriving H and F from history. A null
     * history means "unknown" and uses the conservative defaults.
     */
    public RiskInputs inputsFor(
            TestHistory history,
            double directImpact,
            double indirectImpact,
            double serviceCriticality) {
        if (history == null) {
            return new RiskInputs(
                    directImpact,
                    indirectImpact,
                    DEFAULT_HISTORICAL_RISK,
                    serviceCriticality,
                    DEFAULT_FAILURE_FREQUENCY);
        }
        return new RiskInputs(
                directImpact,
                indirectImpact,
                historicalRisk(history),
                serviceCriticality,
                history.failureFrequency());
    }

    /** Convenience score for a test with optional history. */
    public double score(
            TestHistory history,
            double directImpact,
            double indirectImpact,
            double serviceCriticality) {
        return score(inputsFor(history, directImpact, indirectImpact, serviceCriticality));
    }

    /**
     * Recency signal: {@code 1.0} if the latest completed execution failed,
     * {@code 0.5} if there were failures but the latest execution passed,
     * {@code 0.0} without failures.
     */
    public static double historicalRisk(TestHistory history) {
        Objects.requireNonNull(history, "history must not be null");
        if (!history.hasFailures()) {
            return 0.0;
        }
        return history.lastStatus() == ExecutionState.FAILED ? 1.0 : 0.5;
    }
}
