package org.dspace.testgraph.scheduler;

import java.util.Objects;

/**
 * Terminal outcome of one {@link TestExecutionTask}.
 *
 * <p>Only terminal states are accepted: a result describes a finished
 * execution, exactly like {@link TestExecution} does for the persistent
 * history. {@code exitCode} is the Maven process exit code, or
 * {@link #NO_EXIT_CODE} when no process was started (for example because the
 * runner threw). {@code failureMessage} is the failure detail for
 * {@link ExecutionState#FAILED} and {@code null} otherwise.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record TestExecutionResult(
        TestIdentity identity,
        ExecutionState state,
        int exitCode,
        long durationMs,
        String failureMessage) {

    /** Exit code used when the command produced no process exit status. */
    public static final int NO_EXIT_CODE = -1;

    public TestExecutionResult {
        Objects.requireNonNull(identity, "identity must not be null");
        Objects.requireNonNull(state, "state must not be null");
        if (!state.isTerminal()) {
            throw new IllegalArgumentException(
                    "a result only records finished executions, got " + state);
        }
        if (exitCode < NO_EXIT_CODE) {
            throw new IllegalArgumentException(
                    "exitCode must be >= " + NO_EXIT_CODE + " when present");
        }
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0");
        }
        if (state == ExecutionState.FAILED) {
            if (failureMessage == null || failureMessage.isBlank()) {
                throw new IllegalArgumentException("a FAILED result must carry a failure message");
            }
        } else {
            if (exitCode != 0) {
                throw new IllegalArgumentException(
                        state + " requires exit code 0, got " + exitCode);
            }
            if (failureMessage != null) {
                throw new IllegalArgumentException(
                        state + " must not carry a failure message");
            }
        }
    }

    /** A successful execution. */
    public static TestExecutionResult done(TestIdentity identity, long durationMs) {
        return new TestExecutionResult(identity, ExecutionState.DONE, 0, durationMs, null);
    }

    /** A failed execution with its exit code, duration and failure detail. */
    public static TestExecutionResult failed(
            TestIdentity identity, int exitCode, long durationMs, String failureMessage) {
        return new TestExecutionResult(
                identity, ExecutionState.FAILED, exitCode, durationMs, failureMessage);
    }

    /** An execution that was intentionally not run. */
    public static TestExecutionResult skipped(TestIdentity identity, long durationMs) {
        return new TestExecutionResult(identity, ExecutionState.SKIPPED, 0, durationMs, null);
    }

    public boolean isFailure() {
        return state == ExecutionState.FAILED;
    }
}
