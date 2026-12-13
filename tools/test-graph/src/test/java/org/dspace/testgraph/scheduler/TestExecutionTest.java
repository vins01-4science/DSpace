package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class TestExecutionTest {

    private static final Instant EXECUTED_AT = Instant.parse("2026-01-15T10:30:00Z");

    private static TestExecution execution(ExecutionState status, long durationMs) {
        return new TestExecution(
                "exec-1",
                "abc123",
                "dspace-api",
                "org.dspace.content.ItemServiceTest",
                TestType.UNIT,
                status,
                durationMs,
                EXECUTED_AT);
    }

    @Test
    void carriesSpecFieldsAndExposesIdentity() {
        TestExecution execution = execution(ExecutionState.DONE, 1200L);

        assertEquals("exec-1", execution.executionId());
        assertEquals("abc123", execution.commitSha());
        assertEquals("dspace-api", execution.module());
        assertEquals("org.dspace.content.ItemServiceTest", execution.testClass());
        assertEquals(TestType.UNIT, execution.testType());
        assertEquals(ExecutionState.DONE, execution.status());
        assertEquals(1200L, execution.durationMs());
        assertEquals(EXECUTED_AT, execution.executedAt());
        assertEquals(
                new TestIdentity("dspace-api", "org.dspace.content.ItemServiceTest"),
                execution.identity());
    }

    @Test
    void classifiesCompletedOutcomes() {
        TestExecution success = execution(ExecutionState.DONE, 10L);
        TestExecution failure = execution(ExecutionState.FAILED, 10L);
        TestExecution skipped = execution(ExecutionState.SKIPPED, 0L);

        assertTrue(success.isCompleted());
        assertTrue(success.isSuccess());
        assertFalse(success.isFailure());

        assertTrue(failure.isCompleted());
        assertTrue(failure.isFailure());
        assertFalse(failure.isSuccess());

        assertFalse(skipped.isCompleted());
        assertFalse(skipped.isSuccess());
        assertFalse(skipped.isFailure());
    }

    @Test
    void rejectsInvalidFields() {
        assertThrows(NullPointerException.class, () -> new TestExecution(
                null, "abc123", "dspace-api", "A", TestType.UNIT, ExecutionState.DONE, 1L, EXECUTED_AT));
        assertThrows(IllegalArgumentException.class, () -> new TestExecution(
                "  ", "abc123", "dspace-api", "A", TestType.UNIT, ExecutionState.DONE, 1L, EXECUTED_AT));
        assertThrows(IllegalArgumentException.class, () -> new TestExecution(
                "exec-1", "", "dspace-api", "A", TestType.UNIT, ExecutionState.DONE, 1L, EXECUTED_AT));
        assertThrows(IllegalArgumentException.class, () -> new TestExecution(
                "exec-1", "abc123", " ", "A", TestType.UNIT, ExecutionState.DONE, 1L, EXECUTED_AT));
        assertThrows(IllegalArgumentException.class, () -> new TestExecution(
                "exec-1", "abc123", "dspace-api", " ", TestType.UNIT, ExecutionState.DONE, 1L, EXECUTED_AT));
        assertThrows(IllegalArgumentException.class, () -> new TestExecution(
                "exec-1", "abc123", "dspace-api", "A", TestType.UNIT, ExecutionState.DONE, -1L, EXECUTED_AT));
        assertThrows(NullPointerException.class, () -> new TestExecution(
                "exec-1", "abc123", "dspace-api", "A", null, ExecutionState.DONE, 1L, EXECUTED_AT));
        assertThrows(NullPointerException.class, () -> new TestExecution(
                "exec-1", "abc123", "dspace-api", "A", TestType.UNIT, null, 1L, EXECUTED_AT));
        assertThrows(NullPointerException.class, () -> new TestExecution(
                "exec-1", "abc123", "dspace-api", "A", TestType.UNIT, ExecutionState.DONE, 1L, null));
    }

    @Test
    void rejectsNonTerminalStatusBecauseHistoryRecordsFinishedExecutions() {
        assertThrows(IllegalArgumentException.class, () -> execution(ExecutionState.PENDING, 0L));
        assertThrows(IllegalArgumentException.class, () -> execution(ExecutionState.RUNNING, 0L));
    }
}
