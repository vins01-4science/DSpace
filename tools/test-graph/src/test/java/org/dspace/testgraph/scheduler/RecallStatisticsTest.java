package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link RecallStatistics}.
 *
 * <p>Reference values are the exact Clopper-Pearson lower bounds
 * {@code scipy.stats.beta.ppf(0.025, x, n - x + 1)} computed with scipy 1.8.0
 * on 2026-12-13. The tolerance is far tighter than the 1e-4 precision a
 * reported recall bound needs; it exists to catch formula mistakes, not
 * floating-point noise.</p>
 */
class RecallStatisticsTest {

    private static final double TOLERANCE = 1e-9;

    @Test
    void zeroSuccessesGivesZeroLowerBound() {
        assertEquals(0.0, RecallStatistics.clopperPearsonLowerBound(0, 10), TOLERANCE);
        assertEquals(0.0, RecallStatistics.clopperPearsonLowerBound(0, 300), TOLERANCE);
    }

    @Test
    void zeroTrialsGivesZeroLowerBound() {
        assertEquals(0.0, RecallStatistics.clopperPearsonLowerBound(0, 0), TOLERANCE);
    }

    @Test
    void allSuccessesUsesBetaQuantile() {
        // scipy: beta.ppf(0.025, 10, 1)
        assertEquals(
                0.6915028921812392,
                RecallStatistics.clopperPearsonLowerBound(10, 10),
                TOLERANCE);
    }

    @Test
    void nineOfTenMatchesReference() {
        // scipy: beta.ppf(0.025, 9, 2)
        assertEquals(
                0.5549838829718046,
                RecallStatistics.clopperPearsonLowerBound(9, 10),
                TOLERANCE);
    }

    @Test
    void oneOfTwoMatchesReference() {
        // scipy: beta.ppf(0.025, 1, 2)
        assertEquals(
                0.01257911709342506,
                RecallStatistics.clopperPearsonLowerBound(1, 2),
                TOLERANCE);
    }

    @Test
    void singleSuccessMatchesReference() {
        // scipy: beta.ppf(0.025, 1, 1) == 0.025 exactly
        assertEquals(0.025, RecallStatistics.clopperPearsonLowerBound(1, 1), TOLERANCE);
    }

    @Test
    void halfOfHundredMatchesReference() {
        // scipy: beta.ppf(0.025, 50, 51)
        assertEquals(
                0.39832112950330106,
                RecallStatistics.clopperPearsonLowerBound(50, 100),
                TOLERANCE);
    }

    @Test
    void hundredOfHundredMatchesReference() {
        // scipy: beta.ppf(0.025, 100, 1)
        assertEquals(
                0.9637833073548235,
                RecallStatistics.clopperPearsonLowerBound(100, 100),
                TOLERANCE);
    }

    @Test
    void twoNinetyNineOfThreeHundredMatchesReference() {
        // scipy: beta.ppf(0.025, 299, 2)
        assertEquals(
                0.9815687479519322,
                RecallStatistics.clopperPearsonLowerBound(299, 300),
                TOLERANCE);
    }

    @Test
    void ninetyNinePercentConfidenceMatchesReference() {
        // scipy: beta.ppf(0.005, 100, 1)
        assertEquals(
                0.948395970375896,
                RecallStatistics.clopperPearsonLowerBound(100, 100, 0.99),
                TOLERANCE);
    }

    @Test
    void defaultConfidenceIsNinetyFivePercent() {
        assertEquals(
                RecallStatistics.clopperPearsonLowerBound(50, 100, 0.95),
                RecallStatistics.clopperPearsonLowerBound(50, 100),
                TOLERANCE);
        assertEquals(0.95, RecallStatistics.DEFAULT_CONFIDENCE, TOLERANCE);
    }

    @Test
    void lowerBoundNeverExceedsPointEstimate() {
        for (int trials = 1; trials <= 50; trials++) {
            for (int successes = 0; successes <= trials; successes++) {
                double pointEstimate = (double) successes / trials;
                double lowerBound = RecallStatistics.clopperPearsonLowerBound(successes, trials);
                assertTrue(
                        lowerBound <= pointEstimate + TOLERANCE,
                        "lower bound " + lowerBound + " > point estimate " + pointEstimate
                                + " for " + successes + "/" + trials);
            }
        }
    }

    @Test
    void lowerBoundIsMonotoneInSuccesses() {
        double previous = -1.0;
        for (int successes = 0; successes <= 20; successes++) {
            double current = RecallStatistics.clopperPearsonLowerBound(successes, 20);
            assertTrue(current >= previous, "lower bound decreased at " + successes);
            previous = current;
        }
    }

    @Test
    void ruleOfThreeAtThreeHundredTrialsIsNinetyNinePercent() {
        assertEquals(0.99, RecallStatistics.ruleOfThreeApproximation(300), TOLERANCE);
        assertEquals(0.9, RecallStatistics.ruleOfThreeApproximation(30), TOLERANCE);
        assertEquals(0.995, RecallStatistics.ruleOfThreeApproximation(600), TOLERANCE);
    }

    @Test
    void ruleOfThreeClampsToZero() {
        assertEquals(0.0, RecallStatistics.ruleOfThreeApproximation(0), TOLERANCE);
        assertEquals(0.0, RecallStatistics.ruleOfThreeApproximation(1), TOLERANCE);
        assertEquals(0.0, RecallStatistics.ruleOfThreeApproximation(3), TOLERANCE);
    }

    @Test
    void ruleOfThreeIsOptimisticNotConservative() {
        // The rule of three is a planning approximation, never a valid lower
        // bound: at 300/300 it returns 0.99 while the exact CP bound is 0.98778.
        double exact = RecallStatistics.clopperPearsonLowerBound(300, 300);
        double approximation = RecallStatistics.ruleOfThreeApproximation(300);
        assertEquals(0.9877790253057065, exact, TOLERANCE);
        assertTrue(
                approximation > exact,
                "rule of three must be documented as optimistic: "
                        + approximation + " vs exact " + exact);
        assertTrue(
                RecallStatistics.clopperPearsonLowerBound(368, 368) >= 0.99,
                "368 zero-miss events reach the exact 99% bound");
        assertTrue(
                RecallStatistics.clopperPearsonLowerBound(367, 367) < 0.99,
                "367 zero-miss events do not reach the exact 99% bound");
    }

    @Test
    void matchesTheScipyReferenceValues() {
        // Cross-checked with scipy.stats.beta.ppf(0.025, x, n - x + 1).
        assertEquals(
                0.9900259451730535,
                RecallStatistics.clopperPearsonLowerBound(368, 368),
                TOLERANCE);
        assertEquals(
                0.5158622513140334,
                RecallStatistics.clopperPearsonLowerBound(10, 12),
                TOLERANCE);
    }

    @Test
    void failureEventsAreSizedOnTheExactClopperPearsonBound() {
        // Exact CP sizing, not the rule of three (which would say 300 for 99%).
        assertEquals(368, RecallStatistics.failureEventsForLowerBound(0.99));
        assertEquals(36, RecallStatistics.failureEventsForLowerBound(0.9));
        assertEquals(736, RecallStatistics.failureEventsForLowerBound(0.995));
        assertEquals(0, RecallStatistics.failureEventsForLowerBound(0.0));
        for (double target : new double[] {0.5, 0.9, 0.99, 0.995}) {
            int events = RecallStatistics.failureEventsForLowerBound(target);
            assertTrue(
                    RecallStatistics.clopperPearsonLowerBound(events, events) >= target,
                    "sizing must reach the target: " + events + " for " + target);
            assertTrue(
                    events == 0
                            || RecallStatistics.clopperPearsonLowerBound(events - 1, events - 1)
                                    < target,
                    "sizing must be minimal: " + events + " for " + target);
        }
    }

    @Test
    void largeSampleLowerBoundStaysBelowPointEstimate() {
        // At n >= 5e8 the continued fraction needs thousands of iterations;
        // a silent 300-iteration cap used to return a bound above the estimate.
        for (int trials : new int[] {500_000_000, 1_000_000_000, 2_000_000_000}) {
            int successes = trials / 2;
            double pointEstimate = (double) successes / trials;
            double lowerBound = RecallStatistics.clopperPearsonLowerBound(successes, trials);
            assertTrue(
                    lowerBound <= pointEstimate + TOLERANCE,
                    "lower bound " + lowerBound + " > point estimate " + pointEstimate
                            + " for " + successes + "/" + trials);
            assertTrue(
                    lowerBound > pointEstimate - 0.001,
                    "lower bound should stay close to the estimate, got " + lowerBound);
        }
    }

    @Test
    void largeSampleLowerBoundIsMonotoneInSuccesses() {
        int trials = 500_000_000;
        int base = trials / 2;
        double previous = -1.0;
        for (int offset = -2; offset <= 2; offset++) {
            double current =
                    RecallStatistics.clopperPearsonLowerBound(base + offset, trials);
            assertTrue(current >= previous, "lower bound decreased at " + (base + offset));
            previous = current;
        }
    }

    @Test
    void rejectsInvalidArguments() {
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.clopperPearsonLowerBound(-1, 10));
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.clopperPearsonLowerBound(11, 10));
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.clopperPearsonLowerBound(1, -1));
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.clopperPearsonLowerBound(1, 2, 0.0));
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.clopperPearsonLowerBound(1, 2, 1.0));
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.ruleOfThreeApproximation(-1));
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.failureEventsForLowerBound(1.0));
        assertThrows(
                IllegalArgumentException.class,
                () -> RecallStatistics.failureEventsForLowerBound(-0.1));
    }
}
