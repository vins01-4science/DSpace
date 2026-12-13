package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link ReportAggregator}: per-class Surefire/Failsafe aggregation
 * and the conservative merge with the process verdict.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class ReportAggregatorTest {

    @TempDir
    Path root;

    private static TestIdentity identity(String module, String testClass) {
        return new TestIdentity(module, testClass);
    }

    private static String passingSuite(String testClass) {
        return "<testsuite name=\"" + testClass + "\" tests=\"2\" failures=\"0\""
                + " errors=\"0\" skipped=\"0\">"
                + "<testcase name=\"a\"/><testcase name=\"b\"/></testsuite>";
    }

    private static String failingSuite(String testClass) {
        return "<testsuite name=\"" + testClass + "\" tests=\"1\" failures=\"1\""
                + " errors=\"0\" skipped=\"0\">"
                + "<testcase name=\"a\"><failure message=\"boom\"/></testcase></testsuite>";
    }

    private static String skippedSuite(String testClass) {
        return "<testsuite name=\"" + testClass + "\" tests=\"1\" failures=\"0\""
                + " errors=\"0\" skipped=\"1\">"
                + "<testcase name=\"a\"><skipped/></testcase></testsuite>";
    }

    private void writeReport(
            String module, TestType type, String testClass, String xml) throws IOException {
        Path directory = root.resolve(module)
                .resolve("target")
                .resolve(type == TestType.UNIT ? "surefire-reports" : "failsafe-reports");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("TEST-" + testClass + ".xml"), xml);
    }

    private List<TestExecutionResult> aggregate(
            String module, TestType type, int exitCode, String... testClasses) {
        List<TestIdentity> identities = java.util.Arrays.stream(testClasses)
                .map(testClass -> identity(module, testClass))
                .toList();
        return new ReportAggregator(root).aggregate(module, type, identities, exitCode);
    }

    @Test
    void passingReportsAreDoneForEveryIdentity() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", passingSuite("ATest"));
        writeReport("dspace-api", TestType.UNIT, "org.dspace.b.BTest", passingSuite("BTest"));

        List<TestExecutionResult> results = aggregate(
                "dspace-api", TestType.UNIT, 0, "org.dspace.a.ATest", "org.dspace.b.BTest");

        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.DONE));
    }

    @Test
    void missingReportForOneMemberIsFailedEvenWhenMavenExitsZero() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", passingSuite("ATest"));

        List<TestExecutionResult> results = aggregate(
                "dspace-api", TestType.UNIT, 0, "org.dspace.a.ATest", "org.dspace.b.BTest");

        assertEquals(ExecutionState.DONE, results.get(0).state());
        assertEquals(ExecutionState.FAILED, results.get(1).state());
        assertTrue(results.get(1).failureMessage().contains("no surefire-reports report"));
    }

    @Test
    void noReportAtAllIsFailedNeverDone() {
        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 0, "org.dspace.a.ATest");

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void failingReportIsFailedEvenWhenMavenExitsZero() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", failingSuite("ATest"));

        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 0, "org.dspace.a.ATest");

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("1 failure(s)"));
    }

    @Test
    void skippedReportIsSkipped() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", skippedSuite("ATest"));

        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 0, "org.dspace.a.ATest");

        assertEquals(ExecutionState.SKIPPED, results.get(0).state());
    }

    @Test
    void nonZeroExitMarksAPassingReportFailedAndNeverUpgrades() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", passingSuite("ATest"));

        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 1, "org.dspace.a.ATest");

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("maven exited with 1"));
    }

    @Test
    void nonZeroExitTurnsSkippedIntoFailed() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", skippedSuite("ATest"));

        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 2, "org.dspace.a.ATest");

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void malformedReportIsFailedNotGreen() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", "<testsuite");

        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 0, "org.dspace.a.ATest");

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("unreadable"));
    }

    @Test
    void integrationReportsAreReadFromFailsafeDirectory() throws Exception {
        writeReport("dspace-api", TestType.INTEGRATION, "org.dspace.a.AIT", passingSuite("AIT"));

        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.INTEGRATION, 0, "org.dspace.a.AIT");

        assertEquals(ExecutionState.DONE, results.get(0).state());
    }

    @Test
    void unitAggregationNeverReadsAFailsafeReport() throws Exception {
        writeReport("dspace-api", TestType.INTEGRATION, "org.dspace.a.AIT", passingSuite("AIT"));

        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 0, "org.dspace.a.AIT");

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void testClassWithPathSeparatorsIsRejected() {
        List<TestExecutionResult> results =
                aggregate("dspace-api", TestType.UNIT, 0, "x/../../../../secret/pass");

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("invalid test class"));
    }

    @Test
    void moduleEscapingTheProjectRootIsRejected() {
        ReportAggregator aggregator = new ReportAggregator(root);

        assertThrows(
                IllegalArgumentException.class,
                () -> aggregator.reportDirectory("../outside", TestType.UNIT));
    }

    @Test
    void anIdentityOfAnotherModuleIsRejectedInsteadOfReadingThisModulesReports() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", passingSuite("ATest"));
        ReportAggregator aggregator = new ReportAggregator(root);
        TestIdentity foreign = identity("dspace-other", "org.dspace.a.ATest");

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> aggregator.aggregate("dspace-api", TestType.UNIT, List.of(foreign), 0));

        assertTrue(error.getMessage().contains("dspace-other"), error.getMessage());
    }

    @Test
    void producesDeterministicResultsForPermutedIdentities() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", passingSuite("ATest"));
        writeReport("dspace-api", TestType.UNIT, "org.dspace.b.BTest", failingSuite("BTest"));

        List<TestExecutionResult> forward = aggregate(
                "dspace-api", TestType.UNIT, 0, "org.dspace.a.ATest", "org.dspace.b.BTest");
        List<TestExecutionResult> backward = aggregate(
                "dspace-api", TestType.UNIT, 0, "org.dspace.b.BTest", "org.dspace.a.ATest");

        assertEquals(forward, backward);
    }

    @Test
    void aggregateOfAGroupUsesTheGroupModuleAndTestType() throws Exception {
        writeReport("dspace-api", TestType.UNIT, "org.dspace.a.ATest", passingSuite("ATest"));
        ModuleExecutionGroup group = new ModuleExecutionGroup(
                "dspace-api",
                TestType.UNIT,
                List.of(new ExecutionCandidate(
                        "dspace-api",
                        "org.dspace.a.ATest",
                        TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE,
                        10L)));

        List<TestExecutionResult> results =
                new ReportAggregator(root).aggregate(group, 0);

        assertEquals(1, results.size());
        assertEquals(ExecutionState.DONE, results.get(0).state());
    }

    @Test
    void processVerdictMergeIsConservative() {
        assertEquals(
                ExecutionState.FAILED,
                TestReportLocator.mergeWithProcessVerdict(ExecutionState.DONE, 1));
        assertEquals(
                ExecutionState.FAILED,
                TestReportLocator.mergeWithProcessVerdict(ExecutionState.FAILED, 0));
        assertEquals(
                ExecutionState.SKIPPED,
                TestReportLocator.mergeWithProcessVerdict(ExecutionState.SKIPPED, 0));
        assertEquals(
                ExecutionState.DONE,
                TestReportLocator.mergeWithProcessVerdict(ExecutionState.DONE, 0));
    }
}
