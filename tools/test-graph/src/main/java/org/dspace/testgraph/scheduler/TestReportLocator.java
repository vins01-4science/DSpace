package org.dspace.testgraph.scheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Locates the Surefire/Failsafe XML report of one {@link TestIdentity} and
 * derives its verdict by merging the report state with the Maven process exit
 * code.
 *
 * <p>This is the single place where the report naming convention
 * ({@code TEST-<fqcn>.xml}), the report directory family
 * ({@code surefire-reports} for unit tests, {@code failsafe-reports} for
 * integration tests), module confinement to the project root and the
 * conservative verdict merge live. {@link MavenTestRunner} (process execution
 * and report purge) and {@link ReportAggregator} (per-group aggregation) both
 * delegate here, so the two can never disagree about which file a verdict came
 * from.</p>
 *
 * <p>A test class name must be a fully qualified class name: the report path is
 * built from it, so anything with a path separator is rejected instead of
 * being resolved. Because that check already makes a lexical {@code ..} escape
 * impossible, the report is additionally confined to the report directory by
 * its <em>real</em> path: a symlink under the directory that points outside is
 * rejected, not followed.</p>
 *
 * <p>The merge of the report state with the process verdict is conservative:</p>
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
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
final class TestReportLocator {

    static final String SUREFIRE_REPORTS = "surefire-reports";
    static final String FAILSAFE_REPORTS = "failsafe-reports";

    private static final String REPORT_PREFIX = "TEST-";
    private static final String REPORT_SUFFIX = ".xml";

    /** A fully qualified class name: at least one package segment, no path separators. */
    private static final Pattern TEST_CLASS_NAME = Pattern.compile("^[\\w$]+(\\.[\\w$]+)+$");

    private final Path projectRoot;

    TestReportLocator(Path projectRoot) {
        this.projectRoot = Objects.requireNonNull(projectRoot, "projectRoot must not be null")
                .toAbsolutePath()
                .normalize();
    }

    Path projectRoot() {
        return projectRoot;
    }

    /**
     * Directory Maven writes the reports to for a module and test type.
     */
    Path reportDirectory(String module, TestType testType) {
        Objects.requireNonNull(testType, "testType must not be null");
        return moduleDirectory(module).resolve("target").resolve(reportDirectoryName(testType));
    }

    static String reportDirectoryName(TestType testType) {
        Objects.requireNonNull(testType, "testType must not be null");
        return testType == TestType.UNIT ? SUREFIRE_REPORTS : FAILSAFE_REPORTS;
    }

    /** True for the Surefire/Failsafe XML report naming convention. */
    static boolean isReport(Path file) {
        Objects.requireNonNull(file, "file must not be null");
        String name = file.getFileName().toString();
        return name.startsWith(REPORT_PREFIX) && name.endsWith(REPORT_SUFFIX);
    }

    /**
     * Derives the verdict of one identity from its report and the process exit
     * code. {@code durationMs} is attached to the result unchanged.
     */
    TestExecutionResult verdict(
            TestIdentity identity, TestType testType, int exitCode, long durationMs) {
        Objects.requireNonNull(identity, "identity must not be null");
        Objects.requireNonNull(testType, "testType must not be null");
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0");
        }

        String reportDirectoryName = reportDirectoryName(testType);
        if (!TEST_CLASS_NAME.matcher(identity.testClass()).matches()) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    durationMs,
                    "invalid test class name " + identity.testClass());
        }
        Path directory = reportDirectory(identity.module(), testType);
        Path report = directory
                .resolve(REPORT_PREFIX + identity.testClass() + REPORT_SUFFIX)
                .normalize();
        if (!report.startsWith(directory)) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    durationMs,
                    "report path escapes " + reportDirectoryName + ": " + identity.testClass());
        }
        if (!Files.isRegularFile(report)) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    durationMs,
                    "no " + reportDirectoryName + " report for " + identity.testClass()
                            + " (maven exit code " + exitCode + ")");
        }

        Path realDirectory;
        Path realReport;
        try {
            realDirectory = directory.toRealPath();
            realReport = report.toRealPath();
        } catch (IOException e) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    durationMs,
                    "unreadable " + reportDirectoryName + " report "
                            + report.getFileName() + ": " + describe(e));
        }
        if (!realReport.startsWith(realDirectory)) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    durationMs,
                    "report path escapes " + reportDirectoryName + ": " + identity.testClass());
        }

        TestReportParser.ParsedReport parsed;
        try {
            parsed = TestReportParser.parse(report);
        } catch (Exception e) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    durationMs,
                    "unreadable " + reportDirectoryName + " report "
                            + report.getFileName() + ": " + describe(e));
        }

        ExecutionState state = mergeWithProcessVerdict(parsed.state(), exitCode);
        return switch (state) {
            case DONE -> TestExecutionResult.done(identity, durationMs);
            case SKIPPED -> TestExecutionResult.skipped(identity, durationMs);
            default -> TestExecutionResult.failed(
                    identity,
                    exitCode,
                    durationMs,
                    parsed.failureMessage() != null
                            ? parsed.failureMessage()
                            : "maven exited with " + exitCode);
        };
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
