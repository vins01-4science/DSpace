package org.dspace.testgraph.scheduler;

import java.time.Instant;
import java.util.Objects;

/**
 * Aggregate view of the history of one test class (SPEC §7, {@code TestHistory}).
 *
 * <p>Aggregates are computed over completed executions only
 * ({@link ExecutionState#DONE} and {@link ExecutionState#FAILED}); skipped runs
 * carry no duration or outcome signal. {@code averageDurationMs} is a rolling
 * average over the most recent window configured on
 * {@link TestHistoryRepository}, not an all-time average.</p>
 *
 * <p><strong>Null contract.</strong> {@code module}, {@code testClass},
 * {@code lastExecution} and {@code lastStatus} are never null: passing null is
 * a programming error and fails with {@link NullPointerException}. Unknown
 * history is represented by {@link java.util.Optional#empty()} from
 * {@link TestHistoryRepository#history(String, String)}, never by a
 * {@code TestHistory} with null fields. {@code lastFailure} is the only
 * nullable component: it is null exactly when {@code failureCount == 0}.</p>
 *
 * <p>{@code lastStatus} is the status of the latest completed execution under
 * the deterministic {@code (executedAt, executionId)} order. It is stored
 * explicitly instead of inferring it from {@code lastFailure.equals(lastExecution)}
 * because two executions can share a millisecond: a failure followed by a pass
 * in the same millisecond would otherwise look like a fresh failure.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record TestHistory(
        String module,
        String testClass,
        int executionCount,
        int failureCount,
        double averageDurationMs,
        Instant lastExecution,
        Instant lastFailure,
        ExecutionState lastStatus) {

    public TestHistory {
        Objects.requireNonNull(module, "module must not be null");
        Objects.requireNonNull(testClass, "testClass must not be null");
        Objects.requireNonNull(lastExecution, "lastExecution must not be null");
        Objects.requireNonNull(lastStatus, "lastStatus must not be null");
        if (module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        if (testClass.isBlank()) {
            throw new IllegalArgumentException("testClass must not be blank");
        }
        if (executionCount < 1) {
            throw new IllegalArgumentException(
                    "executionCount must be >= 1; unknown history is represented by Optional.empty()");
        }
        if (failureCount < 0 || failureCount > executionCount) {
            throw new IllegalArgumentException("failureCount must be within [0, executionCount]");
        }
        if (!Double.isFinite(averageDurationMs) || averageDurationMs < 0) {
            throw new IllegalArgumentException("averageDurationMs must be finite and >= 0");
        }
        if (lastStatus != ExecutionState.DONE && lastStatus != ExecutionState.FAILED) {
            throw new IllegalArgumentException(
                    "lastStatus must be a completed execution state, got " + lastStatus);
        }
        if ((failureCount > 0) != (lastFailure != null)) {
            throw new IllegalArgumentException(
                    "lastFailure must be present exactly when failureCount > 0");
        }
        if (lastFailure != null && lastFailure.isAfter(lastExecution)) {
            throw new IllegalArgumentException("lastFailure must not be after lastExecution");
        }
        if (failureCount == 0 && lastStatus == ExecutionState.FAILED) {
            throw new IllegalArgumentException(
                    "lastStatus cannot be FAILED without failures");
        }
        if (lastStatus == ExecutionState.FAILED && !lastFailure.equals(lastExecution)) {
            throw new IllegalArgumentException(
                    "lastStatus FAILED requires lastFailure == lastExecution");
        }
    }

    /** Failures divided by completed executions, in {@code [0, 1]}. */
    public double failureFrequency() {
        return (double) failureCount / executionCount;
    }

    public boolean hasFailures() {
        return failureCount > 0;
    }

    public TestIdentity identity() {
        return new TestIdentity(module, testClass);
    }
}
