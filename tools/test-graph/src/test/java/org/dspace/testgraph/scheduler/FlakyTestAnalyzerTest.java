package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class FlakyTestAnalyzerTest {

    private static final Instant T0 = Instant.parse("2026-02-01T08:00:00Z");

    private static TestExecution execution(int sequence, ExecutionState status) {
        return new TestExecution(
                "e" + sequence,
                "commit",
                "dspace-api",
                "org.dspace.content.ItemServiceTest",
                TestType.UNIT,
                status,
                sequence * 100L,
                T0.plusSeconds(sequence));
    }

    private static List<TestExecution> outcomes(ExecutionState... states) {
        List<TestExecution> executions = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            executions.add(execution(i, states[i]));
        }
        return executions;
    }

    private static final ExecutionState P = ExecutionState.DONE;
    private static final ExecutionState F = ExecutionState.FAILED;
    private static final ExecutionState S = ExecutionState.SKIPPED;

    @Test
    void emptyHistoryIsNotFlaky() {
        FlakyTestAnalyzer.Assessment assessment = new FlakyTestAnalyzer().analyze(List.of());

        assertFalse(assessment.flaky());
        assertTrue(assessment.reasons().get(0).contains("insufficient history"));
    }

    @Test
    void oneExecutionIsNotEnoughEvidence() {
        FlakyTestAnalyzer.Assessment assessment = new FlakyTestAnalyzer().analyze(outcomes(F));

        assertFalse(assessment.flaky());
        assertTrue(assessment.reasons().get(0).contains("insufficient history"));
    }

    @Test
    void alternatingPassFailIsFlaky() {
        FlakyTestAnalyzer.Assessment assessment = new FlakyTestAnalyzer().analyze(outcomes(P, F, P, F));

        assertTrue(assessment.flaky());
        assertTrue(assessment.reasons().stream().anyMatch(reason -> reason.contains("alternating")));
    }

    @Test
    void highFailureFrequencyWithMixedOutcomesIsFlaky() {
        FlakyTestAnalyzer.Assessment assessment = new FlakyTestAnalyzer().analyze(outcomes(F, F, P, F));

        assertTrue(assessment.flaky());
        assertTrue(assessment.reasons().stream()
                .anyMatch(reason -> reason.contains("failure frequency")));
    }

    @Test
    void consistentlyFailingIsNotFlakyButExplained() {
        FlakyTestAnalyzer.Assessment assessment = new FlakyTestAnalyzer().analyze(outcomes(F, F, F, F));

        assertFalse(assessment.flaky());
        assertTrue(assessment.reasons().stream()
                .anyMatch(reason -> reason.contains("consistently failing")));
    }

    @Test
    void consistentlyPassingIsNotFlaky() {
        FlakyTestAnalyzer.Assessment assessment = new FlakyTestAnalyzer().analyze(outcomes(P, P, P, P));

        assertFalse(assessment.flaky());
        assertTrue(assessment.reasons().stream().anyMatch(reason -> reason.contains("no failures")));
    }

    @Test
    void skippedExecutionsAreIgnored() {
        FlakyTestAnalyzer.Assessment assessment =
                new FlakyTestAnalyzer().analyze(outcomes(P, S, F, S, P));

        assertTrue(assessment.flaky());
    }

    @Test
    void inputOrderIsNormalizedByExecutionTime() {
        List<TestExecution> shuffled = new ArrayList<>(outcomes(P, F, P, F));
        Collections.reverse(shuffled);

        FlakyTestAnalyzer.Assessment assessment = new FlakyTestAnalyzer().analyze(shuffled);

        assertTrue(assessment.flaky());
    }

    @Test
    void rejectsMixedIdentitiesInsteadOfSilentlyAnalyzingThem() {
        List<TestExecution> mixed = new ArrayList<>(outcomes(P, F, P));
        mixed.add(new TestExecution(
                "x", "commit", "dspace-server-webapp", "org.dspace.app.rest.ItemIT",
                TestType.INTEGRATION, ExecutionState.DONE, 10L, T0.plusSeconds(9)));

        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> new FlakyTestAnalyzer().analyze(mixed));

        assertTrue(failure.getMessage().contains("single test identity"));
    }

    @Test
    void minExecutionsGatesTheAnalysis() {
        FlakyTestAnalyzer strict = new FlakyTestAnalyzer(
                new FlakyTestAnalyzer.Config(5, 2, 0.5));

        FlakyTestAnalyzer.Assessment assessment = strict.analyze(outcomes(P, F, P, F));

        assertFalse(assessment.flaky());
        assertTrue(assessment.reasons().get(0).contains("insufficient history"));
    }

    @Test
    void minAlternationsIsConfigurable() {
        List<TestExecution> six = outcomes(P, F, P, F, P, F); // 5 changes, frequency 0.50

        assertTrue(new FlakyTestAnalyzer(new FlakyTestAnalyzer.Config(3, 5, 0.9))
                .analyze(six).flaky());
        assertFalse(new FlakyTestAnalyzer(new FlakyTestAnalyzer.Config(3, 6, 0.9))
                .analyze(six).flaky());
    }

    @Test
    void defaultConfigMatchesDocumentedConstants() {
        FlakyTestAnalyzer.Config config = FlakyTestAnalyzer.Config.defaults();

        assertEquals(FlakyTestAnalyzer.DEFAULT_MIN_EXECUTIONS, config.minExecutions());
        assertEquals(FlakyTestAnalyzer.DEFAULT_MIN_ALTERNATIONS, config.minAlternations());
        assertEquals(
                FlakyTestAnalyzer.DEFAULT_FAILURE_FREQUENCY_THRESHOLD,
                config.failureFrequencyThreshold());
    }

    @Test
    void rejectsInvalidConfig() {
        assertThrows(IllegalArgumentException.class, () -> new FlakyTestAnalyzer.Config(1, 2, 0.5));
        assertThrows(IllegalArgumentException.class, () -> new FlakyTestAnalyzer.Config(3, 0, 0.5));
        assertThrows(IllegalArgumentException.class, () -> new FlakyTestAnalyzer.Config(3, 2, 0.0));
        assertThrows(IllegalArgumentException.class, () -> new FlakyTestAnalyzer.Config(3, 2, 1.5));
        assertThrows(IllegalArgumentException.class,
                () -> new FlakyTestAnalyzer.Config(3, 2, Double.NaN));
    }

    @Test
    void assessmentReasonsAreImmutable() {
        FlakyTestAnalyzer.Assessment assessment =
                new FlakyTestAnalyzer.Assessment(false, List.of("one"));

        assertThrows(UnsupportedOperationException.class, () -> assessment.reasons().add("two"));
    }
}
