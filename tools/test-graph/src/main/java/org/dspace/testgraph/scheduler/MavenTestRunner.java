package org.dspace.testgraph.scheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Maven-backed {@link TestRunner} that cross-checks the Surefire/Failsafe XML
 * report of every identity selected by a {@link TestExecutionTask}
 * (OPEN-FINDINGS MF-09).
 *
 * <p>The command exit code alone is not a safe verdict:
 * {@link MavenRunnerAdapter} passes {@code -Dsurefire.failIfNoSpecifiedTests=false}
 * (and the Failsafe equivalent), so a renamed or never-run selected class still
 * exits 0. For every identity this runner therefore looks for
 * {@code TEST-<fqcn>.xml} in the module's report directory and derives the
 * verdict from it:</p>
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
 * <p><strong>Stale reports:</strong> before starting Maven, the module's
 * Surefire and Failsafe report directories are purged of {@code TEST-*.xml}
 * files, so a report left over from a previous run can never satisfy a
 * selected class. If the purge fails the task fails loudly instead of risking
 * a false green.</p>
 *
 * <p>The process itself is injected through {@link ProcessRunner}, so tests
 * never start Maven and can write the reports a real Maven would produce.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class MavenTestRunner implements TestRunner {

    /** Starts one command and returns its exit code. */
    @FunctionalInterface
    public interface ProcessRunner {
        int run(List<String> command) throws IOException, InterruptedException;
    }

    static final String SUREFIRE_REPORTS = "surefire-reports";
    static final String FAILSAFE_REPORTS = "failsafe-reports";

    /** Upper bound for one XML report; anything larger is a verdict, not a parse. */
    static final long MAX_REPORT_BYTES = 64L * 1024 * 1024;

    /** A fully qualified class name: at least one package segment, no path separators. */
    private static final Pattern TEST_CLASS_NAME = Pattern.compile("^[\\w$]+(\\.[\\w$]+)+$");

    private static final String REPORT_PREFIX = "TEST-";
    private static final String REPORT_SUFFIX = ".xml";

    private final Path projectRoot;
    private final ProcessRunner processRunner;

    public MavenTestRunner() {
        this(Path.of("").toAbsolutePath());
    }

    public MavenTestRunner(Path projectRoot) {
        this(projectRoot, MavenTestRunner::runProcess);
    }

    public MavenTestRunner(Path projectRoot, ProcessRunner processRunner) {
        this.projectRoot = Objects.requireNonNull(projectRoot, "projectRoot must not be null")
                .toAbsolutePath()
                .normalize();
        this.processRunner = Objects.requireNonNull(processRunner, "processRunner must not be null");
    }

    @Override
    public List<TestExecutionResult> run(TestExecutionTask task) throws Exception {
        Objects.requireNonNull(task, "task must not be null");
        purgeReports(task.module());

        int exitCode = processRunner.run(task.command());

        List<TestExecutionResult> results = new ArrayList<>(task.identities().size());
        for (TestIdentity identity : task.identities()) {
            results.add(verdict(task.testType(), identity, exitCode));
        }
        return List.copyOf(results);
    }

    /**
     * Directory Maven writes the reports to for a module and test type.
     */
    public Path reportDirectory(String module, TestType testType) {
        Objects.requireNonNull(testType, "testType must not be null");
        return moduleDirectory(module).resolve("target").resolve(reportDirectoryName(testType));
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

    private static String reportDirectoryName(TestType testType) {
        return testType == TestType.UNIT ? SUREFIRE_REPORTS : FAILSAFE_REPORTS;
    }

    private void purgeReports(String module) {
        for (TestType testType : TestType.values()) {
            Path reports = reportDirectory(module, testType);
            if (!Files.isDirectory(reports)) {
                continue;
            }
            List<Path> stale;
            try (Stream<Path> files = Files.list(reports)) {
                stale = files.filter(MavenTestRunner::isReport).toList();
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

    private static boolean isReport(Path file) {
        String name = file.getFileName().toString();
        return name.startsWith(REPORT_PREFIX) && name.endsWith(REPORT_SUFFIX);
    }

    private TestExecutionResult verdict(TestType testType, TestIdentity identity, int exitCode) {
        if (!TEST_CLASS_NAME.matcher(identity.testClass()).matches()) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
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
                    0L,
                    "report path escapes " + reportDirectoryName(testType)
                            + ": " + identity.testClass());
        }
        if (!Files.isRegularFile(report)) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
                    "no " + reportDirectoryName(testType) + " report for "
                            + identity.testClass() + " (maven exit code " + exitCode + ")");
        }

        ReportVerdict parsed;
        try {
            parsed = parse(report);
        } catch (Exception e) {
            return TestExecutionResult.failed(
                    identity,
                    exitCode,
                    0L,
                    "unreadable " + reportDirectoryName(testType) + " report "
                            + report.getFileName() + ": " + describe(e));
        }

        ExecutionState state = parsed.state();
        if (exitCode != 0) {
            // Coarse fallback: a failed command may only make a verdict worse.
            state = ExecutionState.FAILED;
        }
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

    private static ReportVerdict parse(Path report) throws Exception {
        if (Files.size(report) > MAX_REPORT_BYTES) {
            throw new IllegalArgumentException(
                    "report is larger than " + MAX_REPORT_BYTES + " bytes");
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setExpandEntityReferences(false);
        factory.setXIncludeAware(false);

        DocumentBuilder builder = factory.newDocumentBuilder();
        // Never let the parser write to stderr: a malformed report is a verdict.
        builder.setErrorHandler(new ErrorHandler() {
            @Override
            public void warning(SAXParseException exception) {
                // ignored
            }

            @Override
            public void error(SAXParseException exception) throws SAXException {
                throw exception;
            }

            @Override
            public void fatalError(SAXParseException exception) throws SAXException {
                throw exception;
            }
        });
        Document document = builder.parse(report.toFile());
        Element root = document.getDocumentElement();
        if (root == null || !"testsuite".equals(root.getTagName())) {
            throw new IllegalArgumentException("root element is not <testsuite>");
        }

        long tests = longAttributeOrCount(root, "tests", "testcase");
        long failures = longAttributeOrCount(root, "failures", "failure");
        long errors = longAttributeOrCount(root, "errors", "error");
        long skipped = longAttributeOrCount(root, "skipped", "skipped");

        if (failures > 0 || errors > 0) {
            return new ReportVerdict(
                    ExecutionState.FAILED,
                    "report " + report.getFileName() + ": "
                            + failures + " failure(s), " + errors + " error(s)");
        }
        if (tests == 0) {
            // A selected class that executed nothing is not green.
            return new ReportVerdict(
                    ExecutionState.FAILED,
                    "report " + report.getFileName() + ": no tests executed");
        }
        if (skipped >= tests) {
            return new ReportVerdict(ExecutionState.SKIPPED, null);
        }
        return new ReportVerdict(ExecutionState.DONE, null);
    }

    /**
     * Reads a counter as {@code max(declared attribute, child element count)},
     * so a report cannot declare zero failures while carrying a failure child.
     * Counts are {@code long}: a huge attribute must not overflow, and negative
     * or non-numeric values are an invalid report.
     */
    private static long longAttributeOrCount(
            Element root, String attribute, String elementName) {
        NodeList elements = root.getElementsByTagName(elementName);
        long count = elements.getLength();
        if (!root.hasAttribute(attribute)) {
            return count;
        }
        String value = root.getAttribute(attribute).trim();
        long declared;
        try {
            declared = Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "invalid " + attribute + " attribute '" + value + "'", e);
        }
        if (declared < 0) {
            throw new IllegalArgumentException(
                    "negative " + attribute + " attribute '" + value + "'");
        }
        return Math.max(declared, count);
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank()
                ? throwable.getClass().getName()
                : throwable.getClass().getSimpleName() + ": " + message;
    }

    private static int runProcess(List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).inheritIO().start();
        return process.waitFor();
    }

    private record ReportVerdict(ExecutionState state, String failureMessage) {
    }
}
