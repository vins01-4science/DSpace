package org.dspace.testgraph.scheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Aggregates the per-class Surefire/Failsafe reports of executed groups and
 * merges them with the process verdict of the Maven invocation that produced
 * them.
 *
 * <p>Every identity is resolved to {@code TEST-<fqcn>.xml} under the module's
 * report directory (Surefire for unit tests, Failsafe for integration tests)
 * and parsed by {@link TestReportParser}. The merge with the process exit code
 * is conservative:</p>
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
 * <p>Results are sorted by {@link TestIdentity#DETERMINISTIC_ORDER}, so the
 * output does not depend on the input order. Modules are confined to the
 * project root and report paths to the report directory, exactly like
 * {@link MavenTestRunner}.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ReportAggregator {

    private static final String SUREFIRE_REPORTS = "surefire-reports";
    private static final String FAILSAFE_REPORTS = "failsafe-reports";
    private static final String REPORT_PREFIX = "TEST-";
    private static final String REPORT_SUFFIX = ".xml";

    /** A fully qualified class name: at least one package segment, no path separators. */
    private static final Pattern TEST_CLASS_NAME = Pattern.compile("^[\\w$]+(\\.[\\w$]+)+$");

    private final Path projectRoot;

    public ReportAggregator() {
        this(Path.of("").toAbsolutePath());
    }

    public ReportAggregator(Path projectRoot) {
        this.projectRoot = Objects.requireNonNull(projectRoot, "projectRoot must not be null")
                .toAbsolutePath()
                .normalize();
    }

    /**
     * Directory Maven writes the reports to for a module and test type.
     */
    public Path reportDirectory(String module, TestType testType) {
        Objects.requireNonNull(testType, "testType must not be null");
        return moduleDirectory(module)
                .resolve("target")
                .resolve(testType == TestType.UNIT ? SUREFIRE_REPORTS : FAILSAFE_REPORTS);
    }

    /**
     * Aggregates the reports of one group and merges them with the exit code of
     * the Maven process that ran it.
     */
    public List<TestExecutionResult> aggregate(ModuleExecutionGroup group, int exitCode) {
        Objects.requireNonNull(group, "group must not be null");
        return aggregate(group.module(), group.testType(), group.identities(), exitCode);
    }

    /**
     * Aggregates the reports of the given identities for one module and test
     * type, merging every report verdict with the process exit code.
     */
    public List<TestExecutionResult> aggregate(
            String module, TestType testType, List<TestIdentity> identities, int exitCode) {
        Objects.requireNonNull(identities, "identities must not be null");
        Path directory = reportDirectory(module, testType);
        String reportDirectoryName = directory.getFileName().toString();

        TreeMap<TestIdentity, TestExecutionResult> sorted = new TreeMap<>(
                TestIdentity.DETERMINISTIC_ORDER);
        for (TestIdentity identity : identities) {
            Objects.requireNonNull(identity, "identities must not contain null elements");
            sorted.put(identity, verdict(directory, reportDirectoryName, identity, exitCode));
        }
        return List.copyOf(sorted.values());
    }

    /**
     * Conservative merge of one report state with the process verdict.
     *
     * <p>A non-zero exit code can only make the verdict worse, never better;
     * a failing report stays failing on exit 0.</p>
     */
    static ExecutionState mergeWithProcessVerdict(ExecutionState reportState, int exitCode) {
        Objects.requireNonNull(reportState, "reportState must not be null");
        if (exitCode != 0) {
            return ExecutionState.FAILED;
        }
        return reportState;
    }

    private TestExecutionResult verdict(
            Path directory, String reportDirectoryName, TestIdentity identity, int exitCode) {
        if (!TEST_CLASS_NAME.matcher(identity.testClass()).matches()) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
                    "invalid test class name " + identity.testClass());
        }
        Path report = directory
                .resolve(REPORT_PREFIX + identity.testClass() + REPORT_SUFFIX)
                .normalize();
        if (!report.startsWith(directory)) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
                    "report path escapes " + reportDirectoryName + ": " + identity.testClass());
        }
        if (!Files.isRegularFile(report)) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
                    "no " + reportDirectoryName + " report for " + identity.testClass()
                            + " (maven exit code " + exitCode + ")");
        }

        TestReportParser.ParsedReport parsed;
        try {
            parsed = TestReportParser.parse(report);
        } catch (Exception e) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
                    "unreadable " + reportDirectoryName + " report "
                            + report.getFileName() + ": " + describe(e));
        }

        ExecutionState state = mergeWithProcessVerdict(parsed.state(), exitCode);
        return switch (state) {
            case DONE -> TestExecutionResult.done(identity, 0L);
            case SKIPPED -> TestExecutionResult.skipped(identity, 0L);
            default -> TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
                    parsed.failureMessage() != null
                            ? parsed.failureMessage()
                            : "maven exited with " + exitCode);
        };
    }

    /**
     * Resolves a module against the project root and refuses anything that would
     * leave it: an absolute path or a relative one containing {@code ..}.
     */
    private Path moduleDirectory(String module) {
        Objects.requireNonNull(module, "module must not be null");
        Path relative = Path.of(module);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException(
                    "module must be relative to the project root: " + module);
        }
        Path resolved = projectRoot.resolve(relative).normalize();
        if (!resolved.startsWith(projectRoot)) {
            throw new IllegalArgumentException(
                    "module must stay inside the project root: " + module);
        }
        return resolved;
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank()
                ? throwable.getClass().getName()
                : throwable.getClass().getSimpleName() + ": " + message;
    }
}
