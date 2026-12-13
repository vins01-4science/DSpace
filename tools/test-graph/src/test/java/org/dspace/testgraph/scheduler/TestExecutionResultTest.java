package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class TestExecutionResultTest {

    private static final TestIdentity IDENTITY =
            new TestIdentity("dspace-api", "org.dspace.content.ItemServiceTest");

    @Test
    void doneFactoryCarriesIdentityStateExitCodeAndDuration() {
        TestExecutionResult result = TestExecutionResult.done(IDENTITY, 42L);

        assertEquals(IDENTITY, result.identity());
        assertEquals(ExecutionState.DONE, result.state());
        assertEquals(0, result.exitCode());
        assertEquals(42L, result.durationMs());
        assertNull(result.failureMessage());
    }

    @Test
    void failedFactoryKeepsExitCodeDurationAndMessage() {
        TestExecutionResult result = TestExecutionResult.failed(IDENTITY, 1, 120L, "boom");

        assertEquals(IDENTITY, result.identity());
        assertEquals(ExecutionState.FAILED, result.state());
        assertEquals(1, result.exitCode());
        assertEquals(120L, result.durationMs());
        assertEquals("boom", result.failureMessage());
    }

    @Test
    void rejectsNonTerminalState() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.PENDING, 0, 0L, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.RUNNING, 0, 0L, null));
    }

    @Test
    void rejectsInvalidExitCodeAndDuration() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.DONE, -2, 0L, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.DONE, 0, -1L, null));
    }

    @Test
    void rejectsNullIdentityAndState() {
        assertThrows(NullPointerException.class,
                () -> new TestExecutionResult(null, ExecutionState.DONE, 0, 0L, null));
        assertThrows(NullPointerException.class,
                () -> new TestExecutionResult(IDENTITY, null, 0, 0L, null));
    }

    @Test
    void rejectsDoneWithNonZeroExitCode() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.DONE, 1, 0L, null));
    }

    @Test
    void rejectsDoneWithFailureMessage() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.DONE, 0, 0L, "boom"));
    }

    @Test
    void rejectsFailedWithoutMessage() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.FAILED, 1, 0L, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.FAILED, 1, 0L, "   "));
    }

    @Test
    void rejectsSkippedWithNonZeroExitCodeOrFailureMessage() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.SKIPPED, 1, 0L, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionResult(IDENTITY, ExecutionState.SKIPPED, 0, 0L, "boom"));
    }
}
