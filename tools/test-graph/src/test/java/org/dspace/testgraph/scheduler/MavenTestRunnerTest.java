package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for the report cross-check of {@link MavenTestRunner}: the process is
 * always faked, only report files are real.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class MavenTestRunnerTest {

    private static final String MODULE = "dspace-api";
    private static final TestIdentity A = new TestIdentity(MODULE, "org.dspace.a.ATest");
    private static final TestIdentity B = new TestIdentity(MODULE, "org.dspace.b.BTest");

    private static final String PASSING = """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="%s" tests="2" failures="0" errors="0" skipped="0" time="0.1">
              <testcase name="one" classname="%s"/>
              <testcase name="two" classname="%s"/>
            </testsuite>
            """;

    private static final String FAILING = """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="%s" tests="1" failures="1" errors="0" skipped="0" time="0.1">
              <testcase name="one" classname="%s">
                <failure message="boom">stack</failure>
              </testcase>
            </testsuite>
            """;

    private static final String SKIPPED = """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="%s" tests="1" failures="0" errors="0" skipped="1" time="0.1">
              <testcase name="one" classname="%s">
                <skipped/>
              </testcase>
            </testsuite>
            """;

    @TempDir
    Path root;

    private static TestExecutionTask task(TestType testType, TestIdentity... identities) {
        return new TestExecutionTask(List.of(identities), testType, List.of("mvn", "test"));
    }

    private static Path reportPath(Path root, TestType testType, String fqcn) {
        return root.resolve(MODULE).resolve("target")
                .resolve(testType == TestType.UNIT ? "surefire-reports" : "failsafe-reports")
                .resolve("TEST-" + fqcn + ".xml");
    }

    private static Path writeReport(
            Path root, TestType testType, String fqcn, String xml) throws IOException {
        Path report = reportPath(root, testType, fqcn);
        Files.createDirectories(report.getParent());
        Files.writeString(report, xml.formatted(fqcn, fqcn, fqcn));
        return report;
    }

    private static void writeRawReport(
            Path root, TestType testType, String fqcn, String xml) throws IOException {
        Path report = reportPath(root, testType, fqcn);
        Files.createDirectories(report.getParent());
        Files.writeString(report, xml);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (var entries = Files.walk(path)) {
            for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }

    private static TestExecutionResult resultOf(
            List<TestExecutionResult> results, TestIdentity identity) {
        return results.stream()
                .filter(result -> result.identity().equals(identity))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void passingReportsAreDoneForEveryIdentityOfTheGroup() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), PASSING);
            writeReport(root, TestType.UNIT, B.testClass(), PASSING);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A, B));

        assertEquals(2, results.size());
        assertEquals(ExecutionState.DONE, resultOf(results, A).state());
        assertEquals(ExecutionState.DONE, resultOf(results, B).state());
    }

    @Test
    void missingReportForOneGroupMemberIsFailedEvenWhenMavenExitsZero() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), PASSING);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A, B));

        assertEquals(ExecutionState.DONE, resultOf(results, A).state());
        TestExecutionResult missing = resultOf(results, B);
        assertEquals(ExecutionState.FAILED, missing.state());
        assertTrue(missing.failureMessage().contains(B.testClass()));
    }

    @Test
    void noReportAtAllIsFailedNeverDone() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> 0);

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(1, results.size());
        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void failingReportIsFailedEvenWhenMavenExitsZero() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), FAILING);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("failure"));
    }

    @Test
    void skippedReportIsSkipped() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), SKIPPED);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.SKIPPED, results.get(0).state());
    }

    @Test
    void reportWithoutExecutedTestsIsFailedNotSkipped() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="%s" tests="0" failures="0" errors="0" skipped="0"/>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void nonZeroExitMarksAPassingReportFailedAndNeverUpgrades() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), PASSING);
            writeReport(root, TestType.UNIT, B.testClass(), SKIPPED);
            return 1;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A, B));

        assertEquals(ExecutionState.FAILED, resultOf(results, A).state());
        assertEquals(ExecutionState.FAILED, resultOf(results, B).state());
    }

    @Test
    void staleReportFromAPreviousRunIsPurgedAndCannotTurnTheClassGreen() throws Exception {
        Path stale = writeReport(root, TestType.UNIT, A.testClass(), PASSING);
        Files.setLastModifiedTime(stale,
                FileTime.fromMillis(System.currentTimeMillis() - 60_000L));
        MavenTestRunner runner = new MavenTestRunner(root, command -> 0);

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertFalse(Files.exists(stale), "the stale report must be purged before the run");
    }

    @Test
    void staleReportOfAnotherGroupMemberCannotSatisfyItEither() throws Exception {
        Path stale = writeReport(root, TestType.UNIT, B.testClass(), PASSING);
        Files.setLastModifiedTime(stale,
                FileTime.fromMillis(System.currentTimeMillis() - 60_000L));
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), PASSING);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A, B));

        assertEquals(ExecutionState.DONE, resultOf(results, A).state());
        assertEquals(ExecutionState.FAILED, resultOf(results, B).state());
    }

    @Test
    void unitTaskOnlyAcceptsSurefireReports() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            // A Failsafe report for a unit task is in the wrong family.
            writeReport(root, TestType.INTEGRATION, A.testClass(), PASSING);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void integrationTaskReadsFailsafeReports() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.INTEGRATION, A.testClass(), PASSING);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.INTEGRATION, A));

        assertEquals(ExecutionState.DONE, results.get(0).state());
    }

    @Test
    void malformedReportIsFailedNotGreen() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            Path directory = root.resolve(MODULE).resolve("target").resolve("surefire-reports");
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("TEST-" + A.testClass() + ".xml"),
                    "<testsuite name=\"broken\"");
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("unreadable"));
    }

    @Test
    void runsTheTaskCommandUnchanged() throws Exception {
        List<List<String>> executed = new java.util.ArrayList<>();
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            executed.add(command);
            return 0;
        });
        TestExecutionTask task = new TestExecutionTask(
                List.of(A), TestType.UNIT, List.of("mvn", "test", "-Dtest=" + A.testClass()));

        runner.run(task);

        assertEquals(List.of(List.of("mvn", "test", "-Dtest=" + A.testClass())), executed);
    }

    @Test
    void failureElementWinsOverAFailuresAttributeOfZero() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="%s" tests="1" failures="0" errors="0" skipped="0">
                      <testcase name="one" classname="%s">
                        <failure message="boom">stack</failure>
                      </testcase>
                    </testsuite>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void errorElementWinsOverAnErrorsAttributeOfZero() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="%s" tests="1" failures="0" errors="0" skipped="0">
                      <testcase name="one" classname="%s">
                        <error message="kaput">stack</error>
                      </testcase>
                    </testsuite>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void errorsAttributeAloneIsFailed() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="%s" tests="1" failures="0" errors="1" skipped="0">
                      <testcase name="one" classname="%s"/>
                    </testsuite>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("error"));
    }

    @Test
    void negativeCounterIsFailedNeverDone() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="%s" tests="1" failures="-1" errors="0" skipped="0">
                      <testcase name="one" classname="%s"/>
                    </testsuite>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void rootElementThatIsNotATestsuiteIsFailed() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <project tests="5"/>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void attributeLessReportCountsTestcaseElements() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="%s">
                      <testcase name="one" classname="%s"/>
                    </testsuite>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.DONE, results.get(0).state());
    }

    @Test
    void countsLargerThanIntDoNotOverflow() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="%s" tests="2147483648" failures="0" errors="0" skipped="0">
                      <testcase name="one" classname="%s"/>
                    </testsuite>
                    """);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.DONE, results.get(0).state());
    }

    @Test
    void doctypeReportIsFailedAndExternalEntitiesAreNotResolved() throws Exception {
        Path secret = root.resolve("secret.txt");
        Files.writeString(secret, "secret");
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            writeRawReport(root, TestType.UNIT, A.testClass(), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <!DOCTYPE testsuite [<!ENTITY xxe SYSTEM "%s">]>
                    <testsuite name="%s" tests="1" failures="0" errors="0" skipped="0">
                      <testcase name="one" classname="%s">&xxe;</testcase>
                    </testsuite>
                    """.formatted(secret.toUri(), A.testClass(), A.testClass()));
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("unreadable"));
    }

    @Test
    void oversizedReportIsFailedWithoutParsingIt() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            Path report = reportPath(root, TestType.UNIT, A.testClass());
            Files.createDirectories(report.getParent());
            byte[] valid = PASSING.formatted(A.testClass(), A.testClass(), A.testClass())
                    .getBytes(StandardCharsets.UTF_8);
            try (SeekableByteChannel channel = Files.newByteChannel(
                    report,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                channel.write(ByteBuffer.wrap(valid));
                // Trailing whitespace is legal XML: without the size cap this parses.
                channel.position(MavenTestRunner.MAX_REPORT_BYTES);
                channel.write(ByteBuffer.wrap(new byte[] {' '}));
            }
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("unreadable"));
    }

    @Test
    void purgeFailureIsFailLoudAndMavenIsNotStarted() throws Exception {
        Path blocked = reportPath(root, TestType.UNIT, "blocked");
        Files.createDirectories(blocked);
        Files.writeString(blocked.resolve("keep.txt"), "keep");

        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            throw new AssertionError("maven must not start when the purge failed");
        });

        assertThrows(IllegalStateException.class, () -> runner.run(task(TestType.UNIT, A)));
        assertTrue(Files.isDirectory(blocked), "the un-purgeable entry must be left in place");
    }

    @Test
    void moduleEscapingTheProjectRootIsRejectedBeforePurging() throws Exception {
        Path outside = root.resolveSibling(root.getFileName() + "-victim");
        Path reports = outside.resolve("target").resolve("surefire-reports");
        Files.createDirectories(reports);
        Path stale = reports.resolve("TEST-" + A.testClass() + ".xml");
        Files.writeString(stale, PASSING.formatted(A.testClass(), A.testClass(), A.testClass()));
        try {
            MavenTestRunner runner = new MavenTestRunner(root, command -> {
                throw new AssertionError("maven must not run for a rejected module");
            });
            TestIdentity escaping =
                    new TestIdentity("../" + outside.getFileName(), A.testClass());

            assertThrows(IllegalArgumentException.class,
                    () -> runner.run(task(TestType.UNIT, escaping)));
            assertTrue(Files.exists(stale),
                    "reports outside the project root must never be purged");
        } finally {
            deleteRecursively(outside);
        }
    }

    @Test
    void absoluteModuleIsRejected() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> 0);
        TestIdentity absolute =
                new TestIdentity(root.toAbsolutePath().toString(), A.testClass());

        assertThrows(IllegalArgumentException.class,
                () -> runner.run(task(TestType.UNIT, absolute)));
    }

    @Test
    void testClassWithPathSeparatorsIsRejectedAsInvalidName() throws Exception {
        Path secret = root.resolve("secret").resolve("pass.xml");
        Files.createDirectories(secret.getParent());
        Files.writeString(secret, PASSING.formatted("x", "x", "x"));

        MavenTestRunner runner = new MavenTestRunner(root, command -> 0);
        TestIdentity escaping = new TestIdentity(MODULE, "x/../../../../secret/pass");

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, escaping));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("invalid test class"));
    }

    @Test
    void symlinkedReportPointingOutsideTheReportDirectoryIsRejected() throws Exception {
        Path outside = root.resolve("outside");
        Files.createDirectories(outside);
        Path outsideReport = outside.resolve("TEST-" + A.testClass() + ".xml");
        Files.writeString(
                outsideReport, PASSING.formatted(A.testClass(), A.testClass(), A.testClass()));
        Path directory = root.resolve(MODULE).resolve("target").resolve("surefire-reports");
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            Files.createDirectories(directory);
            Files.createSymbolicLink(
                    directory.resolve("TEST-" + A.testClass() + ".xml"), outsideReport);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("escapes"),
                results.get(0).failureMessage());
    }

    @Test
    void resultsCarryTheMeasuredMavenDuration() throws Exception {
        MavenTestRunner runner = new MavenTestRunner(root, command -> {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            writeReport(root, TestType.UNIT, A.testClass(), PASSING);
            return 0;
        });

        List<TestExecutionResult> results = runner.run(task(TestType.UNIT, A));

        assertEquals(ExecutionState.DONE, results.get(0).state());
        assertTrue(results.get(0).durationMs() >= 15,
                "the Maven process duration must be recorded, got "
                        + results.get(0).durationMs());
    }
}
