package org.dspace.testgraph.scheduler;

/**
 * The five normalized inputs of the risk score (SPEC §5.2).
 *
 * <ul>
 *   <li>{@code directImpact} (D): changed code directly covered by the test.</li>
 *   <li>{@code indirectImpact} (I): impact reached transitively through the
 *       dependency graph.</li>
 *   <li>{@code historicalRisk} (H): recent-failure signal from history:
 *       {@code 1.0} when the latest completed execution failed, {@code 0.5}
 *       when failures exist but the latest execution passed, {@code 0.0} when
 *       there is no failure.</li>
 *   <li>{@code serviceCriticality} (S): criticality of the service under test,
 *       from an explicit versioned source.</li>
 *   <li>{@code failureFrequency} (F): failures divided by completed executions
 *       over the whole history. Distinct from H, which only weighs
 *       recency.</li>
 * </ul>
 *
 * <p>Every input is clamped into {@code [0, 1]}: {@code -1} becomes {@code 0},
 * {@code 2} becomes {@code 1}, infinities clamp to the nearest bound. NaN is a
 * programming error and is rejected, because it has no meaningful ordering.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record RiskInputs(
        double directImpact,
        double indirectImpact,
        double historicalRisk,
        double serviceCriticality,
        double failureFrequency) {

    public RiskInputs {
        directImpact = clamp01("directImpact", directImpact);
        indirectImpact = clamp01("indirectImpact", indirectImpact);
        historicalRisk = clamp01("historicalRisk", historicalRisk);
        serviceCriticality = clamp01("serviceCriticality", serviceCriticality);
        failureFrequency = clamp01("failureFrequency", failureFrequency);
    }

    private static double clamp01(String name, double value) {
        if (Double.isNaN(value)) {
            throw new IllegalArgumentException(name + " must not be NaN");
        }
        return Math.max(0.0, Math.min(1.0, value));
    }
}
