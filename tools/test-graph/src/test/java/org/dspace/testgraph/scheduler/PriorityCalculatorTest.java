package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class PriorityCalculatorTest {

    private static final TestIdentity API_A = new TestIdentity("dspace-api", "A");
    private static final TestIdentity API_B = new TestIdentity("dspace-api", "B");
    private static final TestIdentity WEB_A = new TestIdentity("dspace-server-webapp", "A");

    @Test
    void priorityIsRiskOverDurationAsSpecified() {
        PriorityCalculator calculator = new PriorityCalculator();

        // SPEC §5.3: Priority(t) = Risk(t) / max(Duration_t, min_duration_ms).
        assertEquals(0.00025, calculator.score(0.5, 2000L), 1e-12);
        assertEquals(0.0005, calculator.score(1.0, 2000L), 1e-12);
        assertEquals(0.0001, calculator.score(0.1, 1000L), 1e-12);
    }

    @Test
    void durationUsesTheDocumentedFloor() {
        PriorityCalculator calculator = new PriorityCalculator();

        assertEquals(0.001, calculator.score(1.0, 1000L), 1e-12);
        assertEquals(0.001, calculator.score(1.0, 0L), 1e-12);
        assertEquals(0.001, calculator.score(1.0, 100L), 1e-12);
        assertEquals(0.0005, calculator.score(1.0, 2000L), 1e-12);
    }

    @Test
    void floorIsConfigurable() {
        PriorityCalculator calculator = new PriorityCalculator(500L);

        assertEquals(0.002, calculator.score(1.0, 500L), 1e-12);
        assertEquals(0.002, calculator.score(1.0, 10L), 1e-12);
        assertThrows(IllegalArgumentException.class, () -> new PriorityCalculator(0L));
    }

    @Test
    void riskIsClampedIntoTheUnitRange() {
        PriorityCalculator calculator = new PriorityCalculator();

        assertEquals(0.001, calculator.score(2.0, 1000L), 1e-12);
        assertEquals(0.0, calculator.score(-1.0, 1000L), 1e-12);
        assertThrows(IllegalArgumentException.class,
                () -> calculator.score(Double.NaN, 1000L));
    }

    @Test
    void rejectsNegativeDuration() {
        PriorityCalculator calculator = new PriorityCalculator();

        assertThrows(IllegalArgumentException.class, () -> calculator.score(1.0, -1L));
    }

    @Test
    void scoresAreOrderedHighestPriorityFirst() {
        PriorityCalculator calculator = new PriorityCalculator();
        PriorityScore slow = calculator.score(API_A, 1.0, 4000L);
        PriorityScore fast = calculator.score(API_B, 1.0, 1000L);

        assertEquals(List.of(fast, slow), calculator.rank(List.of(slow, fast)));
    }

    @Test
    void equalPrioritiesAreOrderedDeterministicallyByIdentity() {
        PriorityCalculator calculator = new PriorityCalculator();
        PriorityScore web = calculator.score(WEB_A, 1.0, 1000L);
        PriorityScore apiB = calculator.score(API_B, 1.0, 1000L);
        PriorityScore apiA = calculator.score(API_A, 1.0, 1000L);

        assertEquals(
                List.of(apiA, apiB, web),
                calculator.rank(List.of(web, apiB, apiA)));
    }

    @Test
    void priorityScoreCarriesItsInputsAndRejectsInvalidValues() {
        PriorityCalculator calculator = new PriorityCalculator();
        PriorityScore score = calculator.score(API_A, 0.5, 1000L);

        assertEquals(API_A, score.identity());
        assertEquals(0.5, score.risk(), 1e-12);
        assertEquals(1000L, score.durationMs());
        assertEquals(0.0005, score.priority(), 1e-12);

        assertThrows(NullPointerException.class,
                () -> new PriorityScore(null, 0.5, 1000L, 0.0005));
        assertThrows(IllegalArgumentException.class,
                () -> new PriorityScore(API_A, 0.5, 1000L, Double.NaN));
        assertThrows(IllegalArgumentException.class,
                () -> new PriorityScore(API_A, 0.5, -1L, 0.0005));
        assertThrows(IllegalArgumentException.class,
                () -> new PriorityScore(API_A, 1.5, 1000L, 0.0005));
        assertThrows(IllegalArgumentException.class,
                () -> new PriorityScore(API_A, 0.5, 1000L, -0.0005));
    }
}
