package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class RiskScorerTest {

    private static final Instant LAST = Instant.parse("2026-03-01T12:00:00Z");
    private static final Instant BEFORE = Instant.parse("2026-03-01T11:00:00Z");

    private static RiskInputs all(double value) {
        return new RiskInputs(value, value, value, value, value);
    }

    @Test
    void defaultWeightsMatchTheSpecifiedInitialModel() {
        RiskWeights weights = RiskScorer.DEFAULT_WEIGHTS;

        assertEquals(0.35, weights.directImpact());
        assertEquals(0.25, weights.indirectImpact());
        assertEquals(0.20, weights.historicalRisk());
        assertEquals(0.10, weights.serviceCriticality());
        assertEquals(0.10, weights.failureFrequency());
        assertEquals(1.0, weights.total(), 1e-12);
    }

    @Test
    void scoresTheWeightedAverageOfNormalizedInputs() {
        RiskScorer scorer = new RiskScorer();

        assertEquals(0.0, scorer.score(all(0.0)), 1e-12);
        assertEquals(1.0, scorer.score(all(1.0)), 1e-12);
        assertEquals(0.55, scorer.score(new RiskInputs(1.0, 0.0, 1.0, 0.0, 0.0)), 1e-12);
    }

    @Test
    void inputsAreClampedIntoTheUnitRange() {
        RiskInputs inputs = new RiskInputs(-0.5, 1.5, 2.0, -3.0, 0.25);

        assertEquals(0.0, inputs.directImpact());
        assertEquals(1.0, inputs.indirectImpact());
        assertEquals(1.0, inputs.historicalRisk());
        assertEquals(0.0, inputs.serviceCriticality());
        assertEquals(0.25, inputs.failureFrequency());
    }

    @Test
    void nonFiniteInputsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new RiskInputs(Double.NaN, 0, 0, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new RiskInputs(0, 0, 0, 0, Double.NaN));
    }

    @Test
    void weightsAreConfigurableAndNormalized() {
        RiskScorer historyOnly =
                new RiskScorer(new RiskWeights(0, 0, 1, 0, 0));
        assertEquals(0.7, historyOnly.score(new RiskInputs(1, 1, 0.7, 1, 1)), 1e-12);

        RiskScorer doubled =
                new RiskScorer(new RiskWeights(0.7, 0.5, 0.4, 0.2, 0.2));
        assertEquals(1.0, doubled.score(all(1.0)), 1e-12);
    }

    @Test
    void rejectsInvalidWeights() {
        assertThrows(IllegalArgumentException.class,
                () -> new RiskWeights(-0.1, 0.25, 0.20, 0.10, 0.10));
        assertThrows(IllegalArgumentException.class,
                () -> new RiskWeights(Double.NaN, 0.25, 0.20, 0.10, 0.10));
        assertThrows(IllegalArgumentException.class,
                () -> new RiskWeights(0, 0, 0, 0, 0));
    }

    @Test
    void rejectsWeightsWhoseTotalOverflowsToInfinity() {
        assertThrows(IllegalArgumentException.class,
                () -> new RiskWeights(Double.MAX_VALUE, Double.MAX_VALUE, 0, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new RiskWeights(
                        Double.MAX_VALUE, 1e308, 1e308, 1e308, 1e308));
    }

    @Test
    void largestValidWeightStillProducesAFiniteScore() {
        RiskScorer scorer = new RiskScorer(new RiskWeights(Double.MAX_VALUE, 0, 0, 0, 0));

        double score = scorer.score(all(1.0));

        assertTrue(Double.isFinite(score));
        assertEquals(1.0, score, 1e-12);
    }

    @Test
    void missingHistoryUsesConservativeDocumentedDefaults() {
        RiskScorer scorer = new RiskScorer();

        RiskInputs inputs = scorer.inputsFor(null, 0.8, 0.2, 0.5);

        assertEquals(0.8, inputs.directImpact());
        assertEquals(0.2, inputs.indirectImpact());
        assertEquals(RiskScorer.DEFAULT_HISTORICAL_RISK, inputs.historicalRisk());
        assertEquals(0.5, inputs.serviceCriticality());
        assertEquals(RiskScorer.DEFAULT_FAILURE_FREQUENCY, inputs.failureFrequency());
        assertTrue(inputs.historicalRisk() > 0);
        assertTrue(inputs.failureFrequency() > 0);
        assertTrue(Double.isFinite(scorer.score(inputs)));
    }

    @Test
    void historyMapsToDistinctHistoricalAndFrequencySignals() {
        RiskScorer scorer = new RiskScorer();

        TestHistory clean = new TestHistory(
                "dspace-api", "A", 4, 0, 100.0, LAST, null, ExecutionState.DONE);
        RiskInputs cleanInputs = scorer.inputsFor(clean, 0, 0, 0);
        assertEquals(0.0, cleanInputs.historicalRisk());
        assertEquals(0.0, cleanInputs.failureFrequency());

        TestHistory latestFailed = new TestHistory(
                "dspace-api", "A", 4, 1, 100.0, LAST, LAST, ExecutionState.FAILED);
        RiskInputs failedInputs = scorer.inputsFor(latestFailed, 0, 0, 0);
        assertEquals(1.0, failedInputs.historicalRisk());
        assertEquals(0.25, failedInputs.failureFrequency());

        TestHistory recovered = new TestHistory(
                "dspace-api", "A", 4, 1, 100.0, LAST, BEFORE, ExecutionState.DONE);
        RiskInputs recoveredInputs = scorer.inputsFor(recovered, 0, 0, 0);
        assertEquals(0.5, recoveredInputs.historicalRisk());
        assertEquals(0.25, recoveredInputs.failureFrequency());
    }

    @Test
    void historicalRiskTrustsTheLatestStatusWhenTimestampsCollide() {
        // A failure and a later pass in the same millisecond: lastFailure == lastExecution,
        // but the latest execution passed, so H must not claim a fresh failure.
        TestHistory sameMillisecondRecovery = new TestHistory(
                "dspace-api", "A", 4, 1, 100.0, LAST, LAST, ExecutionState.DONE);

        assertEquals(0.5, RiskScorer.historicalRisk(sameMillisecondRecovery));
    }
}
