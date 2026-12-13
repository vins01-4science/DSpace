package org.dspace.testgraph.scheduler;

import java.time.Instant;
import java.util.Objects;

/**
 * One finished execution of a test class, as stored in the persistent history.
 *
 * <p>This is the {@code TestExecution} entity of SPEC §7: identity plus the
 * commit, module, test type, terminal {@link ExecutionState}, duration and
 * timestamp. Only terminal states are accepted ({@link ExecutionState#DONE},
 * {@link ExecutionState#FAILED}, {@link ExecutionState#SKIPPED}) because a
 * history row describes a finished run.</p>
 *
 * <p>{@code executedAt} is persisted at millisecond precision (SQLite stores
 * epoch milliseconds), so values must be compared at that precision after a
 * round trip.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record TestExecution(
        String executionId,
        String commitSha,
        String module,
        String testClass,
        TestType testType,
        ExecutionState status,
        long durationMs,
        Instant executedAt) {

    public TestExecution {
        Objects.requireNonNull(executionId, "executionId must not be null");
        Objects.requireNonNull(commitSha, "commitSha must not be null");
        Objects.requireNonNull(module, "module must not be null");
        Objects.requireNonNull(testClass, "testClass must not be null");
        Objects.requireNonNull(testType, "testType must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(executedAt, "executedAt must not be null");
        if (executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
        }
        if (commitSha.isBlank()) {
            throw new IllegalArgumentException("commitSha must not be blank");
        }
        if (module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        if (testClass.isBlank()) {
            throw new IllegalArgumentException("testClass must not be blank");
        }
        if (!status.isTerminal()) {
            throw new IllegalArgumentException(
                    "history only records finished executions, got " + status);
        }
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0");
        }
    }

    /** Identity of the executed test: {@code (module, testClass)} per SPEC §4.6. */
    public TestIdentity identity() {
        return new TestIdentity(module, testClass);
    }

    /** True when the test actually ran to a pass or fail verdict. */
    public boolean isCompleted() {
        return status == ExecutionState.DONE || status == ExecutionState.FAILED;
    }

    public boolean isSuccess() {
        return status == ExecutionState.DONE;
    }

    public boolean isFailure() {
        return status == ExecutionState.FAILED;
    }
}
