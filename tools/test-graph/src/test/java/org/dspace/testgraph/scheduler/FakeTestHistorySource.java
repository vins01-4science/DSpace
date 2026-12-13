package org.dspace.testgraph.scheduler;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * In-memory {@link TestHistorySource} for deterministic scheduler tests: no
 * clock, no database, only what each test records.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
final class FakeTestHistorySource implements TestHistorySource {

    static final Instant T0 = Instant.parse("2026-02-01T08:00:00Z");

    private final Map<TestIdentity, TestHistory> histories = new HashMap<>();
    private final Map<TestIdentity, List<TestExecution>> executions = new HashMap<>();

    FakeTestHistorySource withHistory(
            String module,
            String testClass,
            int executionCount,
            int failureCount,
            double averageDurationMs,
            ExecutionState lastStatus) {
        TestIdentity identity = new TestIdentity(module, testClass);
        Instant lastExecution = T0.plusSeconds(executionCount);
        Instant lastFailure = failureCount == 0
                ? null
                : lastStatus == ExecutionState.FAILED ? lastExecution : T0;
        histories.put(identity, new TestHistory(
                module,
                testClass,
                executionCount,
                failureCount,
                averageDurationMs,
                lastExecution,
                lastFailure,
                lastStatus));
        return this;
    }

    FakeTestHistorySource withExecutions(
            String module, String testClass, ExecutionState... states) {
        TestIdentity identity = new TestIdentity(module, testClass);
        List<TestExecution> recorded = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            recorded.add(new TestExecution(
                    "e" + i,
                    "commit",
                    module,
                    testClass,
                    TestType.UNIT,
                    states[i],
                    100L,
                    T0.plusSeconds(i)));
        }
        executions.put(identity, List.copyOf(recorded));
        return this;
    }

    @Override
    public Optional<TestHistory> history(TestIdentity identity) {
        return Optional.ofNullable(histories.get(identity));
    }

    @Override
    public List<TestExecution> executions(TestIdentity identity) {
        return executions.getOrDefault(identity, List.of());
    }
}
