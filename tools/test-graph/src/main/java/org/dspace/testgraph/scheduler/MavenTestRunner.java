package org.dspace.testgraph.scheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Maven-backed {@link TestRunner} that cross-checks the Surefire/Failsafe XML
 * report of every identity selected by a {@link TestExecutionTask}
 * (OPEN-FINDINGS MF-09).
 *
 * <p>The command exit code alone is not a safe verdict:
 * {@link MavenRunnerAdapter} passes {@code -Dsurefire.failIfNoSpecifiedTests=false}
 * (and the Failsafe equivalent), so a renamed or never-run selected class still
 * exits 0. For every identity the verdict is derived from
 * {@code TEST-<fqcn>.xml} by {@link TestReportLocator} (through
 * {@link ReportAggregator}), the same shared logic used for group aggregation:</p>
 *
 * <ul>
 *   <li>report present: {@link ExecutionState#DONE},
 *       {@link ExecutionState#FAILED} or {@link ExecutionState#SKIPPED} from
 *       the report;</li>
 *   <li>report absent or unreadable: {@link ExecutionState#FAILED}, never
 *       DONE;</li>
 *   <li>non-zero exit code: a coarse fallback that can only turn a result into
 *       FAILED, never upgrade one.</li>
 * </ul>
 *
 * <p>The duration of the Maven process is measured around the process
 * execution and attached to every result, so execution-duration metrics are
 * real instead of always zero (AC09).</p>
 *
 * <p><strong>Stale reports:</strong> before starting Maven, the module's
 * Surefire and Failsafe report directories are purged of {@code TEST-*.xml}
 * files, so a report left over from a previous run can never satisfy a
 * selected class. If the purge fails the task fails loudly instead of risking
 * a false green.</p>
 *
 * <p>The process itself is injected through {@link ProcessRunner}, so tests
 * never start Maven and can write the reports a real Maven would produce.</p>
 *
 * <p><strong>Reactor parallelism ({@code -T}):</strong> this runner executes one
 * Maven invocation per module group and the command is built with
 * {@code -pl <module>} ({@link MavenRunnerAdapter}), so {@code -T} has nothing
 * to parallelize inside one command. Parallelism across groups belongs to
 * {@link WorkerPool}, whose {@link ResourceLockManager} holds the database,
 * target-directory and external-service locks around each Maven process;
 * passing {@code -T} would hide work inside a Maven process the resource locks
 * cannot see. It is therefore deliberately not used, not even behind a flag.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class MavenTestRunner implements TestRunner {

    /** Starts one command and returns its exit code. */
    @FunctionalInterface
    public interface ProcessRunner {
        int run(List<String> command) throws IOException, InterruptedException;
    }

    /** Upper bound for one XML report; anything larger is a verdict, not a parse. */
    static final long MAX_REPORT_BYTES = TestReportParser.MAX_REPORT_BYTES;

    private final ReportAggregator aggregator;
    private final ProcessRunner processRunner;

    public MavenTestRunner() {
        this(Path.of("").toAbsolutePath());
    }

    public MavenTestRunner(Path projectRoot) {
        this(projectRoot, MavenTestRunner::runProcess);
    }

    public MavenTestRunner(Path projectRoot, ProcessRunner processRunner) {
        this.aggregator = new ReportAggregator(projectRoot);
        this.processRunner = Objects.requireNonNull(processRunner, "processRunner must not be null");
    }

    @Override
    public List<TestExecutionResult> run(TestExecutionTask task) throws Exception {
        Objects.requireNonNull(task, "task must not be null");
        purgeReports(task.module());

        long startedNanos = System.nanoTime();
        int exitCode = processRunner.run(task.command());
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);

        return aggregator.aggregate(
                task.module(), task.testType(), task.identities(), exitCode, durationMs);
    }

    /**
     * Directory Maven writes the reports to for a module and test type.
     */
    public Path reportDirectory(String module, TestType testType) {
        return aggregator.reportDirectory(module, testType);
    }

    private void purgeReports(String module) {
        for (TestType testType : TestType.values()) {
            Path reports = reportDirectory(module, testType);
            if (!Files.isDirectory(reports)) {
                continue;
            }
            List<Path> stale;
            try (Stream<Path> files = Files.list(reports)) {
                stale = files.filter(TestReportLocator::isReport).toList();
            } catch (IOException e) {
                throw new IllegalStateException(
                        "cannot list report directory " + reports + ": " + e.getMessage(), e);
            }
            for (Path report : stale) {
                try {
                    Files.deleteIfExists(report);
                } catch (IOException e) {
                    throw new IllegalStateException(
                            "cannot purge stale report " + report + ": " + e.getMessage(), e);
                }
            }
        }
    }

    private static int runProcess(List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).inheritIO().start();
        return process.waitFor();
    }
}
