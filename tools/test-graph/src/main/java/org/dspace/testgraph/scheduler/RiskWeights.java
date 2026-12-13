package org.dspace.testgraph.scheduler;

/**
 * Weights of the normalized risk score (SPEC §5.2).
 *
 * <p>The default is the initial heuristic
 * {@code 0.35 D + 0.25 I + 0.20 H + 0.10 S + 0.10 F}. Weights are finite and
 * non-negative with a positive total; {@link RiskScorer} divides by the total,
 * so a custom weight set keeps the score in {@code [0, 1]} regardless of scale.
 * The model is configurable by design: it is a heuristic, not a constant.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record RiskWeights(
        double directImpact,
        double indirectImpact,
        double historicalRisk,
        double serviceCriticality,
        double failureFrequency) {

    /** The initial model from SPEC §5.2 / PLAN M3. */
    public static final RiskWeights DEFAULT = new RiskWeights(0.35, 0.25, 0.20, 0.10, 0.10);

    public RiskWeights {
        requireNonNegative("directImpact", directImpact);
        requireNonNegative("indirectImpact", indirectImpact);
        requireNonNegative("historicalRisk", historicalRisk);
        requireNonNegative("serviceCriticality", serviceCriticality);
        requireNonNegative("failureFrequency", failureFrequency);
        double total = directImpact + indirectImpact + historicalRisk
                + serviceCriticality + failureFrequency;
        if (!(total > 0)) {
            throw new IllegalArgumentException("at least one weight must be positive");
        }
        if (!Double.isFinite(total)) {
            throw new IllegalArgumentException(
                    "weights must have a finite total, got " + total);
        }
    }

    /** Sum of all weights; always positive. */
    public double total() {
        return directImpact + indirectImpact + historicalRisk
                + serviceCriticality + failureFrequency;
    }

    private static void requireNonNegative(String name, double value) {
        if (!Double.isFinite(value) || value < 0) {
            throw new IllegalArgumentException(name + " must be finite and >= 0");
        }
    }
}
