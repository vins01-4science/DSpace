package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class TestHistoryTest {

    private static final Instant LAST = Instant.parse("2026-01-15T11:00:00Z");
    private static final Instant LAST_FAILURE = Instant.parse("2026-01-15T10:00:00Z");

    @Test
    void derivesFailureFrequencyAndFailureFlag() {
        TestHistory history = new TestHistory(
                "dspace-api", "A", 4, 1, 250.0, LAST, LAST_FAILURE, ExecutionState.DONE);

        assertEquals(0.25, history.failureFrequency());
        assertTrue(history.hasFailures());
        assertEquals(new TestIdentity("dspace-api", "A"), history.identity());
    }

    @Test
    void reportsZeroFailureFrequencyWhenEverythingPassed() {
        TestHistory history = new TestHistory(
                "dspace-api", "A", 3, 0, 100.0, LAST, null, ExecutionState.DONE);

        assertEquals(0.0, history.failureFrequency());
        assertFalse(history.hasFailures());
    }

    @Test
    void carriesTheStatusOfTheLatestCompletedExecution() {
        TestHistory latestFailed = new TestHistory(
                "dspace-api", "A", 2, 2, 100.0, LAST, LAST, ExecutionState.FAILED);
        TestHistory recovered = new TestHistory(
                "dspace-api", "A", 2, 1, 100.0, LAST, LAST_FAILURE, ExecutionState.DONE);

        assertEquals(ExecutionState.FAILED, latestFailed.lastStatus());
        assertEquals(ExecutionState.DONE, recovered.lastStatus());
    }

    @Test
    void rejectsInconsistentAggregates() {
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", -1, 0, 1.0, LAST, null, ExecutionState.DONE));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 2, 3, 1.0, LAST, LAST_FAILURE, ExecutionState.DONE));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 2, 1, Double.NaN, LAST, LAST_FAILURE, ExecutionState.DONE));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 2, 1, -1.0, LAST, LAST_FAILURE, ExecutionState.DONE));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 0, 0, 0.0, LAST, null, ExecutionState.DONE));
        assertThrows(NullPointerException.class, () -> new TestHistory(
                "dspace-api", "A", 1, 0, 1.0, null, null, ExecutionState.DONE));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 1, 1, 1.0, LAST, null, ExecutionState.DONE));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 1, 0, 1.0, LAST, LAST_FAILURE, ExecutionState.DONE));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                " ", "A", 1, 0, 1.0, LAST, null, ExecutionState.DONE));

        assertThrows(NullPointerException.class, () -> new TestHistory(
                "dspace-api", "A", 1, 0, 1.0, LAST, null, null));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 1, 0, 1.0, LAST, null, ExecutionState.SKIPPED));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 1, 0, 1.0, LAST, null, ExecutionState.FAILED));
        assertThrows(IllegalArgumentException.class, () -> new TestHistory(
                "dspace-api", "A", 1, 1, 1.0, LAST, LAST_FAILURE, ExecutionState.FAILED));
    }
}
