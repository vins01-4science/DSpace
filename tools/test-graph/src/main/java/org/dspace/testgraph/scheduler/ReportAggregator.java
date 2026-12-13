package org.dspace.testgraph.scheduler;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Aggregates the per-class Surefire/Failsafe reports of executed groups and
 * merges them with the process verdict of the Maven invocation that produced
 * them.
 *
 * <p>Report location, module confinement and the verdict merge are delegated
 * to {@link TestReportLocator}, the same class {@link MavenTestRunner} uses:
 * {@code MavenTestRunner} runs the process and purges stale reports, then
 * aggregates the per-identity verdicts through this class, while the group
 * overload aggregates the reports of a whole {@link ModuleExecutionGroup}.
 * There is exactly one implementation of the report naming and of the
 * conservative merge, so the runner and the aggregator cannot disagree.</p>
 *
 * <p>The merge with the process exit code is conservative:</p>
 *
 * <ul>
 *   <li>{@link ExecutionState#FAILED} always wins: a failing report stays
 *       FAILED on exit 0, and a non-zero exit code turns a passing or skipped
 *       report into FAILED;</li>
 *   <li>a missing or unreadable report is never DONE, even on exit 0;</li>
 *   <li>{@link ExecutionState#SKIPPED} is only possible when the report says so
 *       and the process exited 0;</li>
 *   <li>exit 0 with a passing report is the only path to DONE.</li>
 * </ul>
 *
 * <p>Every identity of an aggregation must belong to the module it is
 * aggregated for: the exit code is the verdict of one Maven invocation of that
 * module, so silently reading another module's report directory would
 * attribute a foreign outcome to this process. Results are sorted by
 * {@link TestIdentity#DETERMINISTIC_ORDER}, so the output does not depend on
 * the input order.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ReportAggregator {

    private final TestReportLocator reports;

    public ReportAggregator() {
        this(Path.of("").toAbsolutePath());
    }

    public ReportAggregator(Path projectRoot) {
        this.reports = new TestReportLocator(projectRoot);
    }

    /**
     * Directory Maven writes the reports to for a module and test type.
     */
    public Path reportDirectory(String module, TestType testType) {
        return reports.reportDirectory(module, testType);
    }

    /**
     * Aggregates the reports of one group and merges them with the exit code of
     * the Maven process that ran it.
     */
    public List<TestExecutionResult> aggregate(ModuleExecutionGroup group, int exitCode) {
        Objects.requireNonNull(group, "group must not be null");
        return aggregate(group.module(), group.testType(), group.identities(), exitCode, 0L);
    }

    /**
     * Aggregates the reports of the given identities for one module and test
     * type, merging every report verdict with the process exit code.
     */
    public List<TestExecutionResult> aggregate(
            String module, TestType testType, List<TestIdentity> identities, int exitCode) {
        return aggregate(module, testType, identities, exitCode, 0L);
    }

    /**
     * Aggregates the reports of the given identities for one module and test
     * type, merging every report verdict with the process exit code and
     * attaching the measured process duration to every result.
     *
     * @throws IllegalArgumentException when an identity belongs to another
     *     module than the one the exit code was produced for
     */
    public List<TestExecutionResult> aggregate(
            String module,
            TestType testType,
            List<TestIdentity> identities,
            int exitCode,
            long durationMs) {
        Objects.requireNonNull(module, "module must not be null");
        Objects.requireNonNull(testType, "testType must not be null");
        Objects.requireNonNull(identities, "identities must not be null");
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0");
        }

        TreeMap<TestIdentity, TestExecutionResult> sorted = new TreeMap<>(
                TestIdentity.DETERMINISTIC_ORDER);
        for (TestIdentity identity : identities) {
            Objects.requireNonNull(identity, "identities must not contain null elements");
            if (!identity.module().equals(module)) {
                throw new IllegalArgumentException(
                        "identity " + identity + " belongs to module " + identity.module()
                                + ", not to " + module);
            }
            sorted.put(identity, reports.verdict(identity, testType, exitCode, durationMs));
        }
        return List.copyOf(sorted.values());
    }
}
