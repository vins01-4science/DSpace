package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link MetricsCollector}: aggregation from an execution plan and
 * terminal results, optional historical durations and optional ground truth.
 */
class MetricsCollectorTest {

    private static final double TOLERANCE = 1e-9;

    private final MetricsCollector collector = new MetricsCollector();

    private static TestIdentity id(String testClass) {
        return new TestIdentity("dspace-api", testClass);
    }

    private static ExecutionPlan plan(FallbackReason fallback, TestIdentity... identities) {
        List<ExecutionCandidate> candidates = java.util.Arrays.stream(identities)
                .map(identity -> new ExecutionCandidate(
                        identity.module(),
                        identity.testClass(),
                        TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE,
                        10L))
                .toList();
        return ExecutionPlan.of(
                ExecutionPlan.SCHEMA_VERSION,
                "commit-sha",
                null,
                "index-version",
                ExecutionStrategy.SINGLE_PASS,
                Confidence.HIGH,
                fallback,
                List.of(new ExecutionWave(0, candidates)));
    }

    @Test
    void emptyResultsStillReportTheSelectionAgainstTheUniverse() {
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, id("A"), id("B")), List.of(), 4);
        assertEquals(4, report.totalTests());
        assertEquals(2, report.selectedTests());
        assertEquals(0, report.executedTests());
        assertEquals(0, report.skippedTests());
        assertEquals(0L, report.executionDuration());
        assertEquals(0L, report.firstFeedbackDuration());
        assertEquals(0.0, report.fallbackRate());
        assertEquals(0.5, report.mappingCoverage(), TOLERANCE);
        assertEquals(50.0, report.selectionPercentage(), TOLERANCE);
        assertEquals(0.0, report.averageTestDuration(), TOLERANCE);
        assertEquals(0.0, report.precision(), TOLERANCE);
        assertEquals(0.0, report.recall(), TOLERANCE);
        assertEquals(0.0, report.regressionEscapeRate(), TOLERANCE);
    }

    @Test
    void coverageIsOneOnlyWhenTheUniverseEqualsTheSelection() {
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, id("A"), id("B")), List.of(), 2);
        assertEquals(1.0, report.mappingCoverage(), TOLERANCE);
        assertEquals(100.0, report.selectionPercentage(), TOLERANCE);
    }

    @Test
    void countsTerminalStates() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        TestIdentity c = id("C");
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, a, b, c),
                List.of(
                        TestExecutionResult.done(a, 100),
                        TestExecutionResult.failed(b, 1, 50, "boom"),
                        TestExecutionResult.skipped(c, 0)),
                3);
        // A skipped row is not an execution.
        assertEquals(2, report.executedTests());
        assertEquals(1, report.skippedTests());
        assertEquals(150L, report.executionDuration());
        assertEquals(100L, report.firstFeedbackDuration());
        assertEquals(75.0, report.averageTestDuration(), TOLERANCE);
    }

    @Test
    void skippedRowsAreNotPricedWithHistory() {
        TestIdentity a = id("A");
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, a),
                List.of(TestExecutionResult.skipped(a, 0)),
                Map.of(a, 500L),
                null,
                1);
        assertEquals(0, report.executedTests());
        assertEquals(1, report.skippedTests());
        assertEquals(0L, report.executionDuration());
        assertEquals(0L, report.firstFeedbackDuration());
        assertEquals(0.0, report.averageTestDuration(), TOLERANCE);
    }

    @Test
    void firstFeedbackIsTheFirstResultInCompletionOrder() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, a, b),
                List.of(TestExecutionResult.done(a, 5), TestExecutionResult.done(b, 100)),
                2);
        assertEquals(5L, report.firstFeedbackDuration());
    }

    @Test
    void historicalDurationsFillUnmeasuredResults() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, a, b),
                List.of(TestExecutionResult.done(a, 0), TestExecutionResult.done(b, 100)),
                Map.of(a, 200L, b, 999L),
                null,
                2);
        // a has no measured duration and uses its history; b is measured, history ignored.
        assertEquals(300L, report.executionDuration());
        assertEquals(150.0, report.averageTestDuration(), TOLERANCE);
    }

    @Test
    void fallbackRateIsDerivedFromThePlanReason() {
        TestIdentity a = id("A");
        TestExecutionResult result = TestExecutionResult.done(a, 10);
        assertEquals(
                0.0,
                collector.collect(plan(FallbackReason.NONE, a), List.of(result), 1)
                        .fallbackRate(),
                TOLERANCE);
        assertEquals(
                1.0,
                collector.collect(plan(FallbackReason.GRAPH_UNAVAILABLE, a), List.of(result), 1)
                        .fallbackRate(),
                TOLERANCE);
        assertEquals(
                1.0,
                collector.collect(plan(FallbackReason.GLOBAL_CONFIG_CHANGED, a), List.of(result), 1)
                        .fallbackRate(),
                TOLERANCE);
    }

    @Test
    void mappingCoverageUsesTheExplicitUniverseWhenProvided() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, a, b),
                List.of(TestExecutionResult.done(a, 10)),
                Map.of(),
                null,
                40);
        assertEquals(40, report.totalTests());
        assertEquals(2, report.selectedTests());
        assertEquals(0.05, report.mappingCoverage(), TOLERANCE);
        assertEquals(5.0, report.selectionPercentage(), TOLERANCE);
    }

    @Test
    void precisionRecallAndEscapeRateComeFromGroundTruth() {
        TestIdentity a = id("A");
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, a),
                List.of(TestExecutionResult.done(a, 10)),
                Map.of(),
                new MetricsCollector.GroundTruth(8, 2, 1),
                1);
        assertEquals(0.8, report.precision(), TOLERANCE);
        assertEquals(8.0 / 9.0, report.recall(), TOLERANCE);
        assertEquals(1.0 / 9.0, report.regressionEscapeRate(), TOLERANCE);
    }

    @Test
    void emptyGroundTruthHasPerfectVacuousRecall() {
        TestIdentity a = id("A");
        MetricsReport report = collector.collect(
                plan(FallbackReason.NONE, a),
                List.of(TestExecutionResult.done(a, 10)),
                Map.of(),
                new MetricsCollector.GroundTruth(0, 0, 0),
                1);
        assertEquals(0.0, report.precision(), TOLERANCE);
        assertEquals(1.0, report.recall(), TOLERANCE);
        assertEquals(0.0, report.regressionEscapeRate(), TOLERANCE);
    }

    @Test
    void duplicateSelectedIdentitiesCountOnce() {
        TestIdentity a = id("A");
        ExecutionPlan plan = ExecutionPlan.of(
                ExecutionPlan.SCHEMA_VERSION,
                "commit-sha",
                null,
                "index-version",
                ExecutionStrategy.SINGLE_PASS,
                Confidence.HIGH,
                FallbackReason.NONE,
                List.of(
                        new ExecutionWave(0, List.of(candidate(a))),
                        new ExecutionWave(1, List.of(candidate(a)))));
        MetricsReport report = collector.collect(plan, List.of(), 1);
        assertEquals(1, report.totalTests());
        assertEquals(1, report.selectedTests());
    }

    @Test
    void emptyPlanReportsZeroCoverage() {
        MetricsReport report = collector.collect(ExecutionPlan.empty(), List.of(), 0);
        assertEquals(0, report.totalTests());
        assertEquals(0.0, report.mappingCoverage(), TOLERANCE);
        assertEquals(0.0, report.selectionPercentage(), TOLERANCE);
    }

    @Test
    void rejectsResultsOutsideThePlan() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(
                        ExecutionPlan.empty(), List.of(TestExecutionResult.done(a, 1)), 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(
                        plan(FallbackReason.NONE, a),
                        List.of(TestExecutionResult.done(b, 1)),
                        1));
    }

    @Test
    void rejectsDuplicateResultIdentities() {
        TestIdentity a = id("A");
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(
                        plan(FallbackReason.NONE, a),
                        List.of(
                                TestExecutionResult.done(a, 1),
                                TestExecutionResult.failed(a, 1, 2, "boom")),
                        1));
    }

    @Test
    void rejectsInvalidInputs() {
        TestIdentity a = id("A");
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(null, List.of(), 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(plan(FallbackReason.NONE, a), null, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(
                        plan(FallbackReason.NONE, a),
                        java.util.Arrays.asList(TestExecutionResult.done(a, 1), null),
                        1));
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(
                        plan(FallbackReason.NONE, a),
                        List.of(TestExecutionResult.done(a, 1)),
                        Map.of(a, -1L),
                        null,
                        1));
        assertThrows(
                IllegalArgumentException.class,
                () -> collector.collect(
                        plan(FallbackReason.NONE, a),
                        List.of(),
                        Map.of(),
                        null,
                        0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new MetricsCollector.GroundTruth(-1, 0, 0));
    }

    private static ExecutionCandidate candidate(TestIdentity identity) {
        return new ExecutionCandidate(
                identity.module(),
                identity.testClass(),
                TestType.UNIT,
                ImpactReason.DIRECT_CHANGE,
                10L);
    }
}
