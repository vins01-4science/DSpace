package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ShadowComparison}: false-negative detection, root-cause
 * classification and the blocking flag of the validation summary.
 */
class ShadowComparisonTest {

    private static TestIdentity id(String testClass) {
        return new TestIdentity("dspace-api", testClass);
    }

    private static TestExecutionResult failed(TestIdentity identity) {
        return TestExecutionResult.failed(identity, 1, 10, "boom");
    }

    private static TestExecutionResult passed(TestIdentity identity) {
        return TestExecutionResult.done(identity, 10);
    }

    private static TestExecutionResult skipped(TestIdentity identity) {
        return TestExecutionResult.skipped(identity, 0);
    }

    @Test
    void coveredFailureIsConfirmedNotFalseNegative() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(failed(a)), List.of(failed(a)));
        assertEquals(List.of(), report.falseNegatives());
        assertEquals(1, report.fullSuiteFailures());
        assertEquals(1, report.confirmedFailures());
        assertTrue(report.zeroUnexplainedFalseNegatives());
        assertFalse(report.blocking());
    }

    @Test
    void coveredFailureThatPassesOnRerunIsAFlakyTruePositive() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(failed(a)), List.of(failed(a)), List.of(passed(a)));
        assertEquals(1, report.fullSuiteFailures());
        assertEquals(1, report.confirmedFailures());
        assertEquals(1, report.flakyConfirmedFailures());
        assertEquals(0, report.recallConfirmedFailures());
        assertTrue(report.rerunEvidenceComplete());
    }

    @Test
    void rerunCoverageRequiresARerunRowForEveryFullFailure() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(failed(a), failed(b)),
                List.of(failed(a), failed(b)),
                List.of(failed(a)));
        assertEquals(2, report.confirmedFailures());
        assertEquals(1, report.rerunCoveredFailures());
        assertFalse(report.rerunEvidenceComplete());
    }

    @Test
    void rerunEvidenceIsCompleteWithoutFailures() {
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(passed(id("A"))), List.of(passed(id("A"))));
        assertTrue(report.rerunEvidenceComplete());
    }

    @Test
    void skippedFailingTestIsUnexplainedFalseNegative() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)), List.of(failed(a)));
        assertEquals(1, report.falseNegatives().size());
        assertEquals(
                ShadowComparison.FalseNegativeCategory.UNEXPLAINED,
                report.falseNegatives().get(0).category());
        assertFalse(report.zeroUnexplainedFalseNegatives());
        assertTrue(report.blocking());
    }

    @Test
    void absentFailingTestIsFalseNegative() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(), List.of(failed(a)));
        assertEquals(1, report.falseNegatives().size());
        assertEquals(a, report.falseNegatives().get(0).identity());
    }

    @Test
    void rerunPassMarksTheFalseNegativeFlaky() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)), List.of(failed(a)), List.of(passed(a)));
        assertEquals(
                ShadowComparison.FalseNegativeCategory.FLAKY,
                report.falseNegatives().get(0).category());
        assertTrue(report.zeroUnexplainedFalseNegatives());
        assertFalse(report.blocking());
    }

    @Test
    void anyRerunPassMarksTheFalseNegativeFlaky() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)),
                List.of(failed(a)),
                List.of(failed(a), passed(a)));
        assertEquals(
                ShadowComparison.FalseNegativeCategory.FLAKY,
                report.falseNegatives().get(0).category());
    }

    @Test
    void recordedInfrastructureCauseIsNotUnexplained() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)),
                List.of(failed(a)),
                List.of(failed(a)),
                Map.of(a, ShadowComparison.FalseNegativeCategory.INFRASTRUCTURE));
        assertEquals(
                ShadowComparison.FalseNegativeCategory.INFRASTRUCTURE,
                report.falseNegatives().get(0).category());
        assertTrue(report.zeroUnexplainedFalseNegatives());
        assertFalse(report.hasSelectionDefects());
        assertFalse(report.blocking());
    }

    @Test
    void missedDependencyIsASelectionDefectEvenIfExplained() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)),
                List.of(failed(a)),
                List.of(failed(a)),
                Map.of(a, ShadowComparison.FalseNegativeCategory.MISSED_DEPENDENCY));
        assertTrue(report.zeroUnexplainedFalseNegatives());
        assertTrue(report.hasSelectionDefects());
        assertTrue(report.blocking());
    }

    @Test
    void rerunFailureWithoutCauseStaysUnexplained() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)), List.of(failed(a)), List.of(failed(a)));
        assertEquals(
                ShadowComparison.FalseNegativeCategory.UNEXPLAINED,
                report.falseNegatives().get(0).category());
        assertFalse(report.zeroUnexplainedFalseNegatives());
    }

    @Test
    void selectiveOnlyFailureIsCountedSeparately() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(failed(a), failed(b)), List.of(failed(a), passed(b)));
        assertEquals(1, report.fullSuiteFailures());
        assertEquals(1, report.confirmedFailures());
        assertEquals(1, report.selectiveOnlyFailures());
        assertEquals(0, report.falseNegatives().size());
    }

    @Test
    void duplicateRowsDoNotMaskAFailure() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a), failed(a)), List.of(failed(a)));
        assertEquals(1, report.confirmedFailures());
        assertEquals(0, report.falseNegatives().size());
    }

    @Test
    void passingRetryIsNotAConfirmedFailure() {
        // The last attempt passed: the failure was not confirmed, it is
        // unreproduced, not a false negative either.
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(failed(a), passed(a)), List.of(failed(a)));
        assertEquals(0, report.confirmedFailures());
        assertEquals(1, report.unreproducedFailures());
        assertEquals(0, report.falseNegatives().size());
    }

    @Test
    void failureAfterAPassIsStillConfirmed() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(passed(a), failed(a)), List.of(failed(a)));
        assertEquals(1, report.confirmedFailures());
        assertEquals(0, report.unreproducedFailures());
    }

    @Test
    void canonicalMergeKeepsSkippedOverDone() {
        // ExecutionState defines SKIPPED > DONE; a merged selective state must
        // follow that canonical precedence, so the test counts as missed.
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(passed(a), skipped(a)), List.of(failed(a)));
        assertEquals(1, report.falseNegatives().size());
        assertEquals(0, report.unreproducedFailures());
    }

    @Test
    void recordedFlakyWithoutRerunPassStaysUnexplained() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)),
                List.of(failed(a)),
                List.of(failed(a)),
                Map.of(a, ShadowComparison.FalseNegativeCategory.FLAKY));
        assertEquals(
                ShadowComparison.FalseNegativeCategory.UNEXPLAINED,
                report.falseNegatives().get(0).category());
        assertFalse(report.zeroUnexplainedFalseNegatives());
    }

    @Test
    void recordedFlakyWithRerunPassIsFlaky() {
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(skipped(a)),
                List.of(failed(a)),
                List.of(passed(a)),
                Map.of(a, ShadowComparison.FalseNegativeCategory.FLAKY));
        assertEquals(
                ShadowComparison.FalseNegativeCategory.FLAKY,
                report.falseNegatives().get(0).category());
    }

    @Test
    void selectivePassWithFullFailureIsNotAFalseNegative() {
        // Strict definition: only skipped or unselected tests are candidates.
        TestIdentity a = id("A");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(passed(a)), List.of(failed(a)));
        assertEquals(0, report.falseNegatives().size());
        assertEquals(0, report.confirmedFailures());
        assertEquals(1, report.unreproducedFailures());
    }

    @Test
    void falseNegativesAreSortedByDeterministicIdentityOrder() {
        TestIdentity z = new TestIdentity("dspace-api", "Z");
        TestIdentity a = new TestIdentity("dspace-api", "A");
        TestIdentity m = new TestIdentity("dspace-api", "M");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(), List.of(failed(z), failed(a), failed(m)));
        assertEquals(
                List.of(a, m, z),
                report.falseNegatives().stream()
                        .map(ShadowComparison.FalseNegative::identity)
                        .toList());
    }

    @Test
    void categoryCountsAreSummarized() {
        TestIdentity a = id("A");
        TestIdentity b = id("B");
        TestIdentity c = id("C");
        ShadowComparison.Report report = ShadowComparison.compare(
                List.of(),
                List.of(failed(a), failed(b), failed(c)),
                List.of(passed(a)),
                Map.of(b, ShadowComparison.FalseNegativeCategory.INFRASTRUCTURE));
        assertEquals(1, report.count(ShadowComparison.FalseNegativeCategory.FLAKY));
        assertEquals(1, report.count(ShadowComparison.FalseNegativeCategory.INFRASTRUCTURE));
        assertEquals(1, report.count(ShadowComparison.FalseNegativeCategory.UNEXPLAINED));
        assertEquals(0, report.count(ShadowComparison.FalseNegativeCategory.MISSED_DEPENDENCY));
    }

    @Test
    void rejectsNullInputsAndElements() {
        TestIdentity a = id("A");
        assertThrows(
                IllegalArgumentException.class, () -> ShadowComparison.compare(null, List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> ShadowComparison.compare(List.of(), null));
        assertThrows(
                IllegalArgumentException.class,
                () -> ShadowComparison.compare(Arrays.asList(failed(a), null), List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> ShadowComparison.compare(List.of(), List.of(), null));
        assertThrows(
                IllegalArgumentException.class,
                () -> ShadowComparison.compare(
                        List.of(),
                        List.of(),
                        List.of(),
                        java.util.Collections.singletonMap(a, null)));
    }
}
