package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link ExecuteCommand}: plan consumption, all-groups execution,
 * exit codes, deterministic result rows, metrics aggregation and fail-closed
 * input handling. A {@link FakeTestRunner} stands in for Maven.
 */
class ExecuteCommandTest {

    private static final String INDEX_VERSION =
            "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    /** Upper bound for cross-thread waits: latches and barriers, never sleeps. */
    private static final long TIMEOUT_SECONDS = 10;

    /** Two waves, deliberately not in identity order (webapp first, api second). */
    private static final String PLAN_JSON = """
            {
              "schemaVersion": "1.0",
              "commit": "abc123",
              "baseSha": null,
              "indexVersion": "%s",
              "strategy": "SINGLE_PASS",
              "confidence": "HIGH",
              "fallbackReason": "NONE",
              "waves": [
                { "id": 1, "type": "SINGLE_PASS", "tests": [
                  { "module": "dspace-server-webapp", "testClass": "org.dspace.app.rest.ItemRestIT",
                    "testType": "INTEGRATION", "impactReason": "TRANSITIVE_DEPENDENCY",
                    "confidence": "MEDIUM", "estimatedDurationMs": 20 } ] },
                { "id": 2, "type": "SINGLE_PASS", "tests": [
                  { "module": "dspace-api", "testClass": "org.dspace.a.ATest",
                    "testType": "UNIT", "impactReason": "DIRECT_CHANGE",
                    "confidence": "HIGH", "estimatedDurationMs": 10 } ] }
              ]
            }
            """.formatted(INDEX_VERSION);

    private static final String EMPTY_PLAN_JSON = """
            {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
             "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE","waves":[]}
            """.formatted(INDEX_VERSION);

    @TempDir
    Path tmp;

    private record Cli(int rc, String out, String err) {
    }

    private Cli run(TestRunner runner, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc;
        try (PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
                PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            rc = new ExecuteCommand(runner).run(args, o, e);
        }
        return new Cli(rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Path write(String name, String content) throws IOException {
        Path file = tmp.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    private String[] args(Path plan, Path results, Path metrics) {
        return new String[] {
            "--plan", plan.toString(),
            "--results", results.toString(),
            "--metrics", metrics.toString(),
            "--universe", "4"
        };
    }

    @Test
    void executesEveryWaveAndWritesDeterministicResultsAndMetrics() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("execution-results.json");
        Path metrics = tmp.resolve("execution-metrics.json");
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> task.identities().stream()
                .map(identity -> TestExecutionResult.done(
                        identity, identity.testClass().contains("ATest") ? 10L : 20L))
                .toList();

        Cli cli = run(runner, args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        assertEquals(2, runner.tasks.size(), "one task per wave/group");
        List<ExecuteCommand.ExecutionResultRow> rows =
                ExecuteCommand.parseResults(Files.readString(results));
        assertEquals(
                List.of("dspace-api", "dspace-server-webapp"),
                rows.stream().map(ExecuteCommand.ExecutionResultRow::module).toList());
        assertTrue(rows.stream().allMatch(row -> row.state() == ExecutionState.DONE));

        MetricsReport report = MetricsReport.fromJson(Files.readString(metrics));
        assertEquals(4, report.totalTests(), "the universe is an explicit input, never the plan");
        assertEquals(2, report.selectedTests());
        assertEquals(2, report.executedTests());
        assertEquals(0, report.skippedTests());
        assertEquals(30L, report.executionDuration());
        assertEquals(15.0, report.averageTestDuration(), 1e-9);
        assertEquals(0.5, report.mappingCoverage(), 1e-9);
        assertEquals(50.0, report.selectionPercentage(), 1e-9);
        assertEquals(0.0, report.precision(), 1e-9, "no ground truth -> not evaluated");
        assertEquals(0.0, report.recall(), 1e-9);
        assertEquals(0.0, report.regressionEscapeRate(), 1e-9);
    }

    @Test
    void resultsAreSortedByIdentityAndByteIdenticalAcrossRuns() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path firstResults = tmp.resolve("first-results.json");
        Path firstMetrics = tmp.resolve("first-metrics.json");
        Path secondResults = tmp.resolve("second-results.json");
        Path secondMetrics = tmp.resolve("second-metrics.json");
        FakeTestRunner runner = new FakeTestRunner();

        assertEquals(0, run(runner, args(plan, firstResults, firstMetrics)).rc());
        assertEquals(0, run(runner, args(plan, secondResults, secondMetrics)).rc());

        String json = Files.readString(firstResults);
        assertEquals(json, Files.readString(secondResults));
        assertEquals(Files.readString(firstMetrics), Files.readString(secondMetrics));
        List<ExecuteCommand.ExecutionResultRow> rows = ExecuteCommand.parseResults(json);
        assertEquals(
                List.of(
                        new TestIdentity("dspace-api", "org.dspace.a.ATest"),
                        new TestIdentity("dspace-server-webapp", "org.dspace.app.rest.ItemRestIT")),
                rows.stream()
                        .map(row -> new TestIdentity(row.module(), row.testClass()))
                        .toList());
    }

    @Test
    void allGroupsExecuteBeforeExitingWhenOneFails() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        FakeTestRunner runner = new FakeTestRunner();
        // Wave 1 (webapp) fails: wave 2 (api) must still be dispatched.
        runner.behavior = task -> task.identities().stream()
                .map(identity -> identity.testClass().contains("ItemRestIT")
                        ? TestExecutionResult.failed(identity, 7, 42L, "assertion failed")
                        : TestExecutionResult.done(identity, 5L))
                .toList();

        Cli cli = run(runner, args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_EXECUTION_FAILED, cli.rc(), cli.err());
        assertEquals(2, runner.tasks.size(), "the later wave still ran after the failure");
        assertEquals(
                "org.dspace.a.ATest",
                runner.tasks.get(1).identities().get(0).testClass(),
                "the second dispatched wave is the one after the failing wave");
        List<ExecuteCommand.ExecutionResultRow> rows =
                ExecuteCommand.parseResults(Files.readString(results));
        assertEquals(2, rows.size());
        ExecuteCommand.ExecutionResultRow failed = rows.stream()
                .filter(row -> row.testClass().contains("ItemRestIT"))
                .findFirst()
                .orElseThrow();
        assertEquals(ExecutionState.FAILED, failed.state());
        assertEquals(7, failed.exitCode());
        assertEquals(42L, failed.durationMs());
        assertEquals("assertion failed", failed.failureMessage());
        assertEquals(2, MetricsReport.fromJson(Files.readString(metrics)).executedTests());
    }

    @Test
    void runnerExceptionIsAFailureNotAGreenResult() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> {
            throw new IllegalStateException("maven exploded");
        };

        Cli cli = run(runner, args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_EXECUTION_FAILED, cli.rc(), cli.err());
        List<ExecuteCommand.ExecutionResultRow> rows =
                ExecuteCommand.parseResults(Files.readString(results));
        assertEquals(2, rows.size());
        assertTrue(rows.stream().allMatch(row -> row.state() == ExecutionState.FAILED));
        assertTrue(rows.stream().allMatch(row -> row.exitCode() == TestExecutionResult.NO_EXIT_CODE));
        assertTrue(rows.stream().allMatch(row -> row.failureMessage().contains("maven exploded")));
        assertEquals(0, MetricsReport.fromJson(Files.readString(metrics)).skippedTests());
    }

    @Test
    void skippedIdentityIsNotGreen() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> task.identities().stream()
                .map(identity -> identity.testClass().contains("ATest")
                        ? TestExecutionResult.skipped(identity, 0L)
                        : TestExecutionResult.done(identity, 1L))
                .toList();

        Cli cli = run(runner, args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_EXECUTION_FAILED, cli.rc(),
                "only an all-DONE run is green");
        assertEquals(1, MetricsReport.fromJson(Files.readString(metrics)).skippedTests());
    }

    @Test
    void emptyPlanExecutesNothingAndExitsZero() throws IOException {
        Path plan = write("plan.json", EMPTY_PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        FakeTestRunner runner = new FakeTestRunner();

        Cli cli = run(runner, "--plan", plan.toString(),
                "--results", results.toString(), "--metrics", metrics.toString(),
                "--universe", "0");

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        assertTrue(runner.tasks.isEmpty());
        assertEquals(List.of(), ExecuteCommand.parseResults(Files.readString(results)));
        MetricsReport report = MetricsReport.fromJson(Files.readString(metrics));
        assertEquals(0, report.totalTests());
        assertEquals(0, report.selectedTests());
        assertEquals(0.0, report.selectionPercentage(), 1e-9);
    }

    @Test
    void unreadablePlanReturnsInvalidInput() throws IOException {
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");

        Cli cli = run(new FakeTestRunner(), args(tmp.resolve("absent.json"), results, metrics));

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc());
        assertTrue(cli.err().contains("ExecuteCommand"), cli.err());
        assertFalse(Files.exists(results));
        assertFalse(Files.exists(metrics));
    }

    @Test
    void malformedPlanJsonReturnsInvalidInput() throws IOException {
        Path plan = write("plan.json", "{not json");

        Cli cli = run(new FakeTestRunner(), args(plan, tmp.resolve("r.json"), tmp.resolve("m.json")));

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc());
        assertTrue(cli.err().contains("ExecuteCommand"), cli.err());
    }

    @Test
    void planRejectedByTheValidatorReturnsInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON.replace(INDEX_VERSION, "banana"));

        Cli cli = run(new FakeTestRunner(), args(plan, tmp.resolve("r.json"), tmp.resolve("m.json")));

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc());
        assertTrue(cli.err().contains("indexVersion"), cli.err());
    }

    @Test
    void duplicateIdentityAcrossWavesReturnsInvalidInput() throws IOException {
        Path plan = write("plan.json", """
                {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
                 "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
                 "waves":[
                   {"id":1,"type":"SINGLE_PASS","tests":[
                     {"module":"dspace-api","testClass":"org.dspace.DupTest",
                      "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]},
                   {"id":2,"type":"SINGLE_PASS","tests":[
                     {"module":"dspace-api","testClass":"org.dspace.DupTest",
                      "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
                """.formatted(INDEX_VERSION));

        Cli cli = run(new FakeTestRunner(), args(plan, tmp.resolve("r.json"), tmp.resolve("m.json")));

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc());
        assertTrue(cli.err().contains("Duplicate"), cli.err());
    }

    @Test
    void writeFailureReturnsInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path metrics = tmp.resolve("metrics.json");

        Cli cli = run(
                new FakeTestRunner(),
                args(plan, tmp.resolve("absent-dir/results.json"), metrics));

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc());
        assertTrue(cli.err().contains("ExecuteCommand"), cli.err());
        assertFalse(Files.exists(metrics));
    }

    @Test
    void groundTruthAndUniverseOptionsFeedTheMetrics() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");

        Cli cli = run(
                new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "10",
                "--ground-truth", "8,2,1");

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        MetricsReport report = MetricsReport.fromJson(Files.readString(metrics));
        assertEquals(10, report.totalTests());
        assertEquals(20.0, report.selectionPercentage(), 1e-9);
        assertEquals(0.8, report.precision(), 1e-9);
        assertEquals(8.0 / 9.0, report.recall(), 1e-9);
        assertEquals(1.0 / 9.0, report.regressionEscapeRate(), 1e-9);
    }

    @Test
    void invalidOptionsReturnInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path out = tmp.resolve("o.json");
        String[] valid = args(plan, out, out);

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, run(new FakeTestRunner(), "--nope").rc());
        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, run(new FakeTestRunner(), "--plan").rc());
        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, run(new FakeTestRunner()).rc());
        assertEquals(
                ExecuteCommand.EXIT_INVALID_INPUT,
                run(new FakeTestRunner(), valid[0], valid[1], valid[2], valid[3],
                        valid[4], valid[5], "--universe", "nope").rc());
        assertEquals(
                ExecuteCommand.EXIT_INVALID_INPUT,
                run(new FakeTestRunner(), valid[0], valid[1], valid[2], valid[3],
                        valid[4], valid[5], "--ground-truth", "1,2").rc());
        assertEquals(
                ExecuteCommand.EXIT_INVALID_INPUT,
                run(new FakeTestRunner(), valid[0], valid[1], valid[2], valid[3],
                        valid[4], valid[5], "--repo-root", tmp.resolve("absent-dir").toString()).rc());
    }

    @Test
    void helpReturnsZeroAndPrintsUsage() {
        Cli cli = run(new FakeTestRunner(), "--help");

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc());
        assertTrue(cli.out().contains("ExecuteCommand"), cli.out());
        assertFalse(cli.out().isBlank());
    }

    @Test
    void repoRootIsPassedToTheRunnerFactory() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path repoRoot = tmp.resolve("repo");
        Files.createDirectories(repoRoot);
        FakeTestRunner runner = new FakeTestRunner();
        AtomicReference<Path> captured = new AtomicReference<>();
        ExecuteCommand command = new ExecuteCommand((Function<Path, TestRunner>) root -> {
            captured.set(root);
            return runner;
        });

        int rc = command.run(
                new String[] {
                    "--plan", plan.toString(),
                    "--results", tmp.resolve("r.json").toString(),
                    "--metrics", tmp.resolve("m.json").toString(),
                    "--repo-root", repoRoot.toString(),
                    "--universe", "4"
                },
                new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(new ByteArrayOutputStream()));

        assertEquals(ExecuteCommand.EXIT_SUCCESS, rc);
        assertEquals(repoRoot.toAbsolutePath().normalize(), captured.get());
    }

    @Test
    void missingUniverseReturnsInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");

        Cli cli = run(new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString());

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc(),
                "the universe has no safe default: it must never come from the plan");
        assertTrue(cli.err().contains("--universe"), cli.err());
        assertFalse(Files.exists(results));
        assertFalse(Files.exists(metrics));
    }

    @Test
    void universeSmallerThanTheSelectionReturnsInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");

        Cli cli = run(new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "1");

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc(),
                "selected tests cannot exceed the universe");
        assertTrue(cli.err().contains("totalTestUniverse"), cli.err());
        assertFalse(Files.exists(results));
        assertFalse(Files.exists(metrics));
    }

    @Test
    void repeatedOptionKeepsTheLastValue() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");

        Cli cli = run(new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "4",
                "--universe", "10");

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        assertEquals(10, MetricsReport.fromJson(Files.readString(metrics)).totalTests());
    }

    @Test
    void oversizedPlanReturnsInvalidInput() throws IOException {
        Path plan = tmp.resolve("huge-plan.json");
        // Sparse file: one byte past the cap, without allocating the whole size.
        try (FileChannel channel = FileChannel.open(
                plan, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[] {' '}), ExecuteCommand.MAX_PLAN_BYTES);
        }
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");

        Cli cli = run(new FakeTestRunner(), args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc(),
                "a plan over the cap is invalid input, not an OOM");
        assertTrue(cli.err().contains("plan is larger than"), cli.err());
        assertFalse(Files.exists(results));
        assertFalse(Files.exists(metrics));
    }

    @Test
    void metricsWriteFailureLeavesNoResultsFile() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("absent-dir/metrics.json");

        Cli cli = run(new FakeTestRunner(), args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc());
        assertFalse(Files.exists(results),
                "a partially written output pair must never be left behind");
        assertFalse(Files.exists(metrics));
    }

    @Test
    void interruptionStopsRemainingWavesAndUnexecutedIdentitiesAreNotGreen() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        FakeTestRunner runner = new FakeTestRunner();
        runner.onRun = task -> {
            if (task.identities().stream()
                    .anyMatch(identity -> identity.testClass().contains("ItemRestIT"))) {
                Thread.currentThread().interrupt();
            }
        };

        Cli cli;
        try {
            cli = run(runner, args(plan, results, metrics));
        } finally {
            Thread.interrupted(); // clear the flag for the rest of the suite
        }

        assertEquals(ExecuteCommand.EXIT_EXECUTION_FAILED, cli.rc(), cli.err());
        assertEquals(1, runner.tasks.size(), "no wave is dispatched after an interrupt");
        List<ExecuteCommand.ExecutionResultRow> rows =
                ExecuteCommand.parseResults(Files.readString(results));
        assertEquals(2, rows.size(), "every selected identity is still reported");
        ExecuteCommand.ExecutionResultRow unexecuted = rows.stream()
                .filter(row -> row.testClass().contains("ATest"))
                .findFirst()
                .orElseThrow();
        assertEquals(ExecutionState.FAILED, unexecuted.state(),
                "a test that never ran is not green");
        assertTrue(unexecuted.failureMessage().contains("interrupted"),
                unexecuted.failureMessage());
        assertEquals(1, MetricsReport.fromJson(Files.readString(metrics)).executedTests());
    }

    @Test
    void interruptedRunPublishesNoPartialJsonAndTheRetryCompletes() throws Exception {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        Path historyFile = tmp.resolve("history.db");
        seedHistory(historyFile, "dspace-api", "org.dspace.a.ATest", ExecutionState.DONE, 100L);
        seedHistory(historyFile, "dspace-server-webapp",
                "org.dspace.app.rest.ItemRestIT", ExecutionState.DONE, 100L);

        // First attempt: the runner interrupts the thread after the first group,
        // as a cancelled CI run would.
        FakeTestRunner interrupted = new FakeTestRunner();
        interrupted.onRun = task -> {
            if (task.identities().stream()
                    .anyMatch(identity -> identity.testClass().contains("ItemRestIT"))) {
                Thread.currentThread().interrupt();
            }
        };
        Cli first;
        try {
            first = run(interrupted,
                    "--history", historyFile.toString(),
                    "--retention", "20,30",
                    "--plan", plan.toString(),
                    "--results", results.toString(),
                    "--metrics", metrics.toString(),
                    "--universe", "4");
        } finally {
            // A retry driver clears the flag the cancelled attempt left set.
            Thread.interrupted();
        }

        assertEquals(ExecuteCommand.EXIT_EXECUTION_FAILED, first.rc(), first.err());
        assertEquals(1, interrupted.tasks.size(), "no group is dispatched after the interrupt");
        // No partial JSON: both files are complete and parseable, and every
        // selected identity has a terminal verdict (never a truncated array).
        List<ExecuteCommand.ExecutionResultRow> firstRows =
                ExecuteCommand.parseResults(Files.readString(results));
        assertEquals(2, firstRows.size(), "the interrupted attempt reports every selected identity");
        assertTrue(firstRows.stream().allMatch(row -> row.state().isTerminal()));
        ExecuteCommand.ExecutionResultRow unexecuted = firstRows.stream()
                .filter(row -> row.testClass().contains("ATest"))
                .findFirst()
                .orElseThrow();
        assertEquals(ExecutionState.FAILED, unexecuted.state(), "a test that never ran is not green");
        MetricsReport.fromJson(Files.readString(metrics)); // metrics JSON is complete too

        // Retry to the SAME output paths: it must replace the interrupted
        // attempt with a complete, all-DONE result.
        FakeTestRunner retry = new FakeTestRunner();
        Cli second = run(retry,
                "--history", historyFile.toString(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "4");

        assertEquals(ExecuteCommand.EXIT_SUCCESS, second.rc(), second.err());
        assertEquals(2, retry.tasks.size(), "the retry executes every group again");
        List<ExecuteCommand.ExecutionResultRow> retryRows =
                ExecuteCommand.parseResults(Files.readString(results));
        assertEquals(2, retryRows.size());
        assertTrue(retryRows.stream().allMatch(row -> row.state() == ExecutionState.DONE),
                "the retry must leave no FAILED row from the interrupted attempt");
        assertEquals(2, MetricsReport.fromJson(Files.readString(metrics)).executedTests());
    }

    @Test
    void firstFeedbackDurationFollowsResultOrderNotPlanOrder() throws IOException {
        // Wave 1 lists the slow test first; the executor returns identities in
        // its deterministic order, which is the completion order observed here.
        Path plan = write("plan.json", """
                {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
                 "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
                 "waves":[
                   {"id":1,"type":"SINGLE_PASS","tests":[
                     {"module":"dspace-api","testClass":"org.dspace.ZSlowTest",
                      "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"},
                     {"module":"dspace-api","testClass":"org.dspace.AFastTest",
                      "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
                """.formatted(INDEX_VERSION));
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> task.identities().stream()
                .map(identity -> TestExecutionResult.done(
                        identity, identity.testClass().contains("ZSlow") ? 100L : 7L))
                .toList();

        Cli cli = run(runner, args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        MetricsReport report = MetricsReport.fromJson(Files.readString(metrics));
        assertEquals(7L, report.firstFeedbackDuration(),
                "first feedback is the first completed result, not the first plan row");
        assertEquals(107L, report.executionDuration());
    }

    /** One wave with two integration groups in different modules. */
    private static final String TWO_IT_GROUPS_PLAN_JSON = """
            {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
             "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
             "waves":[
               {"id":1,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-api","testClass":"org.dspace.a.AIT",
                  "testType":"INTEGRATION","impactReason":"DIRECT_CHANGE","confidence":"HIGH"},
                 {"module":"dspace-server-webapp","testClass":"org.dspace.b.BIT",
                  "testType":"INTEGRATION","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
            """.formatted(INDEX_VERSION);

    /** One wave with two unit groups in different modules. */
    private static final String TWO_UNIT_GROUPS_PLAN_JSON = """
            {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
             "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
             "waves":[
               {"id":1,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-api","testClass":"org.dspace.a.ATest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"},
                 {"module":"dspace-server-webapp","testClass":"org.dspace.b.BTest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
            """.formatted(INDEX_VERSION);

    /** Two waves, integration first: with no unit capacity the IT wave would run first. */
    private static final String IT_THEN_UNIT_PLAN_JSON = """
            {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
             "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
             "waves":[
               {"id":1,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-api","testClass":"org.dspace.a.AIT",
                  "testType":"INTEGRATION","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]},
               {"id":2,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-server-webapp","testClass":"org.dspace.b.BTest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
            """.formatted(INDEX_VERSION);

    /** Two waves, unit first: with no integration capacity the UT wave would run first. */
    private static final String UNIT_THEN_IT_PLAN_JSON = """
            {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
             "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
             "waves":[
               {"id":1,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-api","testClass":"org.dspace.a.ATest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]},
               {"id":2,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-server-webapp","testClass":"org.dspace.b.BIT",
                  "testType":"INTEGRATION","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
            """.formatted(INDEX_VERSION);

    /**
     * Runner that records per-group intervals and makes concurrently running
     * groups meet at a barrier. A serialized run lets the barrier time out, so
     * {@link #overlapped} stays false; a concurrent run trips it.
     */
    private static final class RecordingRunner implements TestRunner {

        private final CyclicBarrier barrier;
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxActive = new AtomicInteger();
        private final AtomicBoolean overlapped = new AtomicBoolean();
        private final Map<String, long[]> intervals = new ConcurrentHashMap<>();

        RecordingRunner(int parties) {
            this.barrier = new CyclicBarrier(parties);
        }

        @Override
        public List<TestExecutionResult> run(TestExecutionTask task) {
            long start = System.nanoTime();
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                overlapped.set(true);
            } catch (TimeoutException | BrokenBarrierException ignored) {
                // Serialized: the other group cannot reach the barrier.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                active.decrementAndGet();
                intervals.put(
                        task.identity().module(),
                        new long[] {start, System.nanoTime()});
            }
            return task.identities().stream()
                    .map(identity -> TestExecutionResult.done(identity, 1L))
                    .toList();
        }
    }

    private static String[] withOptions(String[] base, String... options) {
        String[] merged = new String[base.length + options.length];
        System.arraycopy(options, 0, merged, 0, options.length);
        System.arraycopy(base, 0, merged, options.length, base.length);
        return merged;
    }

    private static void assertNoOverlap(Map<String, long[]> intervals, String first, String second) {
        long[] left = intervals.get(first);
        long[] right = intervals.get(second);
        assertTrue(left != null && right != null, intervals.toString());
        assertTrue(left[1] <= right[0] || right[1] <= left[0],
                "execution intervals must not overlap: " + intervals);
    }

    @Test
    void workersOptionSerializesIntegrationGroupsSharingADatabase() throws IOException {
        Path plan = write("plan.json", TWO_IT_GROUPS_PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        // Integration capacity 2: only the resource locks can serialize the
        // two IT groups (they share the production external services).
        RecordingRunner runner = new RecordingRunner(2);

        Cli cli = run(runner, withOptions(
                args(plan, results, metrics), "--workers", "2", "--it-workers", "2"));

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        assertFalse(runner.overlapped.get(), "two IT groups must never run at the same time");
        assertEquals(1, runner.maxActive.get());
        assertNoOverlap(runner.intervals, "dspace-api", "dspace-server-webapp");
    }

    @Test
    void workersOptionRunsUnitGroupsInParallel() throws IOException {
        Path plan = write("plan.json", TWO_UNIT_GROUPS_PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        // Three workers, one reserved for integration: two unit workers.
        RecordingRunner runner = new RecordingRunner(2);

        Cli cli = run(runner, withOptions(
                args(plan, results, metrics), "--workers", "3", "--it-workers", "1"));

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        assertTrue(runner.overlapped.get(), "two unit groups must run at the same time");
        assertEquals(2, runner.maxActive.get());
    }

    @Test
    void withoutWorkersOptionExecutionStaysSequential() throws IOException {
        Path plan = write("plan.json", TWO_UNIT_GROUPS_PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        RecordingRunner runner = new RecordingRunner(1);

        Cli cli = run(runner, args(plan, results, metrics));

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        assertEquals(1, runner.maxActive.get(), "the default path must stay sequential");
        assertEquals(2, ExecuteCommand.parseResults(Files.readString(results)).size());
    }

    /** One wave with three groups: two unit modules and one integration module. */
    private static final String THREE_GROUPS_PLAN_JSON = """
            {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
             "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
             "waves":[
               {"id":1,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-api","testClass":"org.dspace.a.ATest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"},
                 {"module":"dspace-oai","testClass":"org.dspace.oai.OaiIT",
                  "testType":"INTEGRATION","impactReason":"DIRECT_CHANGE","confidence":"HIGH"},
                 {"module":"dspace-server-webapp","testClass":"org.dspace.b.BTest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
            """.formatted(INDEX_VERSION);

    @Test
    void workersReproduceTheSequentialResultsAndMetrics() throws IOException {
        Path plan = write("plan.json", THREE_GROUPS_PLAN_JSON);
        Path sequentialResults = tmp.resolve("sequential-results.json");
        Path sequentialMetrics = tmp.resolve("sequential-metrics.json");
        Path firstResults = tmp.resolve("first-results.json");
        Path firstMetrics = tmp.resolve("first-metrics.json");
        Path secondResults = tmp.resolve("second-results.json");
        Path secondMetrics = tmp.resolve("second-metrics.json");
        TestRunner runner = task -> task.identities().stream()
                .map(identity -> TestExecutionResult.done(identity, 7L))
                .toList();

        assertEquals(0, run(runner, args(plan, sequentialResults, sequentialMetrics)).rc());
        assertEquals(0, run(runner, withOptions(
                        args(plan, firstResults, firstMetrics),
                        "--workers", "3", "--it-workers", "1"))
                .rc());
        assertEquals(0, run(runner, withOptions(
                        args(plan, secondResults, secondMetrics),
                        "--workers", "3", "--it-workers", "1"))
                .rc());

        String baseline = Files.readString(sequentialResults);
        assertEquals(baseline, Files.readString(firstResults),
                "parallel execution must reproduce the sequential result rows");
        assertEquals(baseline, Files.readString(secondResults));
        assertEquals(Files.readString(sequentialMetrics), Files.readString(firstMetrics),
                "parallel execution must reproduce the sequential metrics aggregation");
        assertEquals(Files.readString(sequentialMetrics), Files.readString(secondMetrics));
    }

    @Test
    void aWorkerSplitWithoutTheCapacityAPlanNeedsIsRejectedBeforeExecution() throws IOException {
        Path itThenUnit = write("it-unit.json", IT_THEN_UNIT_PLAN_JSON);
        Path unitThenIt = write("unit-it.json", UNIT_THEN_IT_PLAN_JSON);
        Path out = tmp.resolve("o.json");
        Path metrics = tmp.resolve("m.json");
        AtomicInteger executions = new AtomicInteger();
        TestRunner runner = task -> {
            executions.incrementAndGet();
            return task.identities().stream()
                    .map(identity -> TestExecutionResult.done(identity, 1L))
                    .toList();
        };

        // --it-workers == --workers: zero unit capacity.
        Cli noUnit = run(runner, withOptions(
                args(itThenUnit, out, metrics), "--workers", "2", "--it-workers", "2"));
        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, noUnit.rc());
        assertTrue(noUnit.err().contains("unit capacity"), noUnit.err());
        assertEquals(0, executions.get(),
                "no wave may run before the capacity check, or its results are lost");

        // --it-workers 0: zero integration capacity.
        executions.set(0);
        Cli noIntegration = run(runner, withOptions(
                args(unitThenIt, out, metrics), "--workers", "2", "--it-workers", "0"));
        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, noIntegration.rc());
        assertTrue(noIntegration.err().contains("integration capacity"), noIntegration.err());
        assertEquals(0, executions.get());
    }

    @Test
    void invalidWorkerOptionsReturnInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path out = tmp.resolve("o.json");
        String[] valid = args(plan, out, out);

        Cli zero = run(new FakeTestRunner(), withOptions(valid, "--workers", "0"));
        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, zero.rc());
        assertTrue(zero.err().contains("--workers must be >= 1"), zero.err());

        Cli negative = run(new FakeTestRunner(), withOptions(valid, "--workers", "-1"));
        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, negative.rc());
        assertTrue(negative.err().contains("--workers must be >= 1"), negative.err());

        Cli overSplit = run(new FakeTestRunner(),
                withOptions(valid, "--workers", "2", "--it-workers", "3"));
        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, overSplit.rc());
        assertTrue(
                overSplit.err().contains("--it-workers must not exceed --workers"),
                overSplit.err());
    }

    /** One wave with two groups; history favours the identity that is second in plan order. */
    private static final String PRIORITY_PLAN_JSON = """
            {"schemaVersion":"1.0","commit":"abc123","indexVersion":"%s",
             "strategy":"SINGLE_PASS","confidence":"HIGH","fallbackReason":"NONE",
             "waves":[
               {"id":1,"type":"SINGLE_PASS","tests":[
                 {"module":"dspace-api","testClass":"org.dspace.a.SlowCleanTest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"},
                 {"module":"dspace-server-webapp","testClass":"org.dspace.b.FastFailingTest",
                  "testType":"UNIT","impactReason":"DIRECT_CHANGE","confidence":"HIGH"}]}]}
            """.formatted(INDEX_VERSION);

    private void seedHistory(
            Path database,
            String module,
            String testClass,
            ExecutionState lastStatus,
            long durationMs) throws Exception {
        try (TestHistoryRepository history = new TestHistoryRepository(database)) {
            history.save(new TestExecution(
                    "exec-" + module + "-" + testClass,
                    "commit",
                    module,
                    testClass,
                    TestType.UNIT,
                    lastStatus,
                    durationMs,
                    Instant.parse("2026-02-01T08:00:00Z")));
        }
    }

    @Test
    void historyOptionOrdersGroupsByPriority() throws Exception {
        Path plan = write("priority-plan.json", PRIORITY_PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        Path historyFile = tmp.resolve("history.db");
        seedHistory(historyFile, "dspace-api", "org.dspace.a.SlowCleanTest",
                ExecutionState.DONE, 5000L);
        seedHistory(historyFile, "dspace-server-webapp", "org.dspace.b.FastFailingTest",
                ExecutionState.FAILED, 1000L);
        FakeTestRunner runner = new FakeTestRunner();

        Cli cli = run(runner,
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "2",
                "--history", historyFile.toString());

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        assertEquals(
                List.of("dspace-server-webapp", "dspace-api"),
                runner.tasks.stream().map(task -> task.command().get(3)).toList(),
                "the faster, riskier group must be dispatched first");
    }

    @Test
    void historyRecordsThisRunAndTheNextRunRanksByIt() throws Exception {
        Path plan = write("priority-plan.json", PRIORITY_PLAN_JSON);
        Path historyFile = tmp.resolve("history.db");

        // First run: no history yet, so plan order. The slow clean test passes,
        // the fast one fails - exactly the signal the ranking should learn.
        FakeTestRunner first = new FakeTestRunner();
        first.behavior = task -> task.identities().stream()
                .map(identity -> identity.testClass().contains("SlowCleanTest")
                        ? TestExecutionResult.done(identity, 5000L)
                        : TestExecutionResult.failed(identity, 7, 1000L, "boom"))
                .toList();
        Cli firstCli = run(first,
                "--plan", plan.toString(),
                "--results", tmp.resolve("results.json").toString(),
                "--metrics", tmp.resolve("metrics.json").toString(),
                "--universe", "2",
                "--history", historyFile.toString());

        assertEquals(ExecuteCommand.EXIT_EXECUTION_FAILED, firstCli.rc(), firstCli.err());
        try (TestHistoryRepository history = new TestHistoryRepository(historyFile)) {
            List<TestExecution> slow =
                    history.executions("dspace-api", "org.dspace.a.SlowCleanTest");
            assertEquals(1, slow.size(), "the executed identity must be recorded");
            assertEquals(ExecutionState.DONE, slow.get(0).status());
            assertEquals(5000L, slow.get(0).durationMs());
            List<TestExecution> fast =
                    history.executions("dspace-server-webapp", "org.dspace.b.FastFailingTest");
            assertEquals(1, fast.size(), "the failed identity must be recorded too");
            assertEquals(ExecutionState.FAILED, fast.get(0).status());
        }

        // Second run on the same store: the recorded failure/duration flips the
        // dispatch order even though the plan is unchanged.
        FakeTestRunner second = new FakeTestRunner();
        Cli secondCli = run(second,
                "--plan", plan.toString(),
                "--results", tmp.resolve("results.json").toString(),
                "--metrics", tmp.resolve("metrics.json").toString(),
                "--universe", "2",
                "--history", historyFile.toString());

        assertEquals(ExecuteCommand.EXIT_SUCCESS, secondCli.rc(), secondCli.err());
        assertEquals(
                List.of("dspace-server-webapp", "dspace-api"),
                second.tasks.stream().map(task -> task.command().get(3)).toList(),
                "the next run must rank by the history the previous one recorded");
    }

    @Test
    void unusableHistoryIsAWarningNotAGate() throws Exception {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        Path historyDir = Files.createDirectories(tmp.resolve("history"));
        Path historyFile = historyDir.resolve("test-history.db");
        Files.writeString(historyFile, "this is not a sqlite database");

        Cli cli = run(new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "4",
                "--history", historyFile.toString());

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(),
                "history is an optimization: an unusable store must not fail the gate");
        assertTrue(cli.err().contains("ignoring unusable test history"), cli.err());
        assertTrue(Files.exists(tmp.resolve("history-unusable/test-history.db.unusable")),
                "the unusable store must be kept as a backup outside the uploaded directory");
        try (TestHistoryRepository history = new TestHistoryRepository(historyFile)) {
            assertEquals(1, history.executions("dspace-api", "org.dspace.a.ATest").size(),
                    "a fresh store bootstraps and records this run");
        }
        // The uploaded directory is `history/`: it must contain the store only,
        // never the backup (or every run would re-download and re-upload it).
        try (var files = Files.list(historyDir)) {
            assertEquals(
                    List.of("test-history.db"),
                    files.map(file -> file.getFileName().toString()).sorted().toList(),
                    "the uploaded history directory must stay clean");
        }
    }

    @Test
    void historyWriteFailureIsAWarningNotAGate() throws Exception {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        Path historyFile = tmp.resolve("history.db");
        try (TestHistoryRepository history = new TestHistoryRepository(historyFile)) {
            // schema only: the store opens and reads fine
        }
        // Poison writes at save() time: a valid store whose next INSERT fails.
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + historyFile);
                var statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER fail_history_save BEFORE INSERT ON test_execution "
                    + "BEGIN SELECT RAISE(ABORT, 'injected write failure'); END");
        }

        Cli cli = run(new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "4",
                "--history", historyFile.toString());

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(),
                "a history write failure must not fail the gate: " + cli.err());
        assertTrue(cli.err().contains("test history not updated"), cli.err());
        assertEquals(2, ExecuteCommand.parseResults(Files.readString(results)).size(),
                "the run verdicts are still published");
        assertTrue(Files.exists(tmp.resolve("metrics.json")), "metrics are still published");
    }

    @Test
    void retentionOptionPrunesTheHistoryStoreAfterTheRun() throws Exception {
        Path plan = write("plan.json", PLAN_JSON);
        Path results = tmp.resolve("results.json");
        Path metrics = tmp.resolve("metrics.json");
        Path historyFile = tmp.resolve("history.db");
        try (TestHistoryRepository history = new TestHistoryRepository(historyFile)) {
            history.save(new TestExecution(
                    "ancient",
                    "commit",
                    "dspace-api",
                    "org.dspace.a.OldTest",
                    TestType.UNIT,
                    ExecutionState.DONE,
                    10L,
                    Instant.EPOCH.plusSeconds(1)));
        }

        Cli cli = run(new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", results.toString(),
                "--metrics", metrics.toString(),
                "--universe", "4",
                "--history", historyFile.toString(),
                "--retention", "10,1");

        assertEquals(ExecuteCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        try (TestHistoryRepository history = new TestHistoryRepository(historyFile)) {
            assertEquals(List.of(),
                    history.executions("dspace-api", "org.dspace.a.OldTest"),
                    "the configured retention must run on the store lifecycle");
        }
    }

    @Test
    void retentionWithoutHistoryIsInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);

        Cli cli = run(new FakeTestRunner(),
                "--plan", plan.toString(),
                "--results", tmp.resolve("r.json").toString(),
                "--metrics", tmp.resolve("m.json").toString(),
                "--universe", "4",
                "--retention", "10,1");

        assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc());
        assertTrue(cli.err().contains("--retention requires --history"), cli.err());
    }

    @Test
    void invalidRetentionIsInvalidInput() throws IOException {
        Path plan = write("plan.json", PLAN_JSON);
        Path historyFile = tmp.resolve("history.db");

        for (String invalid : List.of("10", "0,1", "10,0", "10,x")) {
            Cli cli = run(new FakeTestRunner(),
                    "--plan", plan.toString(),
                    "--results", tmp.resolve("r.json").toString(),
                    "--metrics", tmp.resolve("m.json").toString(),
                    "--universe", "4",
                    "--history", historyFile.toString(),
                    "--retention", invalid);
            assertEquals(ExecuteCommand.EXIT_INVALID_INPUT, cli.rc(), invalid);
        }
    }
}
