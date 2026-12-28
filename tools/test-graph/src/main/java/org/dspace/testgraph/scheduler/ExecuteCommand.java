package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Entry point that consumes a serialized {@link ExecutionPlan} and executes it.
 *
 * <p>The plan is read with {@link PlanSerializer}, validated with
 * {@link PlanValidator} and then executed wave by wave through
 * {@link WaveExecutor}. Every wave is dispatched even after a failure: a
 * failing group never short-circuits the remaining groups or waves. The runner
 * is injected ({@link TestRunner}); the command-line default is a
 * {@link MavenTestRunner} rooted at {@code --repo-root} for report lookup and
 * module resolution. Maven itself is started without a working directory, so
 * the child process inherits the JVM working directory: launch
 * {@code ExecuteCommand} from the repository root (or with a working directory
 * equal to {@code --repo-root}), otherwise Maven writes its reports outside
 * the root the runner reads. Tests inject a fake runner and never start
 * Maven.</p>
 *
 * <p><strong>Outputs.</strong> {@code --results} receives a deterministic JSON
 * array with one row per identity, sorted by {@code (module, testClass)}:
 * {@code module, testClass, state, exitCode, durationMs, failureMessage}.
 * {@code --metrics} receives the {@link MetricsReport} JSON of
 * {@link MetricsCollector}: all SPEC §11 metrics, durations taken from the
 * results, and the ground-truth fields (precision, recall, regression escape
 * rate) only evaluated when {@code --ground-truth <tp>,<fp>,<fn>} is provided.
 * The full test universe is a required explicit input ({@code --universe}) and
 * is never inferred from the plan selection, which would make the gated
 * efficiency metric vacuously 100%; it must be at least the number of selected
 * tests. {@code firstFeedbackDuration} follows the order results actually came
 * back in (wave order, then the executor's deterministic order within a wave),
 * not plan order. Durations are the measured wall time of the Maven process,
 * shared by every identity of the group it ran ({@link MavenTestRunner} through
 * {@link ReportAggregator}): real but coarse. Per-test durations are a
 * documented residual - {@link TestReportParser} reads only the verdict from
 * the Surefire/Failsafe XML, not the per-testcase {@code time} attributes, so
 * persisted history cannot yet distinguish tests inside one group (the
 * ranking's 1000 ms duration floor bounds the resulting noise). Both output
 * files are written through temporary siblings and
 * renamed into place: a failed write leaves no partial output behind.</p>
 *
 * <p><strong>Exit codes.</strong></p>
 * <ul>
 *   <li>{@value #EXIT_SUCCESS}: every identity is {@link ExecutionState#DONE}.
 *       An empty plan executes nothing and exits 0 (vacuously nothing failed);
 *       it still writes an empty results array and a zeroed metrics report.</li>
 *   <li>{@value #EXIT_EXECUTION_FAILED}: at least one identity is not DONE.
 *       {@link ExecutionState#FAILED} is the normal case; a
 *       {@link ExecutionState#SKIPPED} identity also exits 1 because a selected
 *       test that did not run is not evidence of success (fail closed). An
 *       interrupted run stops the remaining waves and marks every identity
 *       without a verdict FAILED.</li>
 *   <li>{@value #EXIT_INVALID_INPUT}: usage error, unreadable plan, invalid
 *       plan JSON, a plan rejected by the validator, invalid option values or a
 *       failure while writing the results/metrics files. Nothing is ever
 *       reported green on this path.</li>
 * </ul>
 *
 * <pre>
 * ExecuteCommand --plan &lt;file&gt; --universe &lt;n&gt; [--results &lt;file&gt;] \
 *                [--metrics &lt;file&gt;] [--repo-root &lt;dir&gt;] [--ground-truth &lt;tp,fp,fn&gt;] \
 *                [--history &lt;file&gt;] [--retention &lt;keep,days&gt;] \
 *                [--workers &lt;n&gt;] [--it-workers &lt;n&gt;]
 * </pre>
 *
 * <p><strong>Workers.</strong> The default ({@code --workers 1}) keeps the
 * sequential executor. With {@code --workers n}, {@code n > 1}, the waves are
 * dispatched through a {@link WorkerPool} of {@code n} workers and every IT
 * group is guarded by {@link ResourceLockManager} with the
 * {@link DSpaceIntegrationResourceResolver} of the repository root: groups that
 * share a database, a target directory or an external service never overlap.
 * {@code --it-workers} (default 1) is the integration capacity inside the
 * pool; the remaining capacity runs unit groups. Keeping the IT default at one
 * mirrors the DSpace test environment, where integration tests share the test
 * database; raise it only with container/workspace isolation.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ExecuteCommand {

    /** Every identity is DONE (an empty plan is included). */
    public static final int EXIT_SUCCESS = 0;

    /** At least one identity is not DONE: FAILED, SKIPPED or missing. */
    public static final int EXIT_EXECUTION_FAILED = 1;

    /** Usage error, unreadable/invalid plan, invalid option or write failure. */
    public static final int EXIT_INVALID_INPUT = 2;

    private static final String DEFAULT_RESULTS =
            "target/test-graph/plan/execution-results.json";
    private static final String DEFAULT_METRICS =
            "target/test-graph/plan/execution-metrics.json";

    /** Upper bound for the plan file; anything larger is invalid input, not an OOM. */
    static final int MAX_PLAN_BYTES = 64 * 1024 * 1024;

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .build();

    private static final TypeReference<List<ExecutionResultRow>> RESULT_ROWS =
            new TypeReference<>() {
            };

    private static final String USAGE = String.join(
            System.lineSeparator(),
            "Usage: ExecuteCommand --plan <file> --universe <n> [options]",
            "  --plan <file>            serialized ExecutionPlan JSON (required)",
            "  --universe <n>           full test universe for coverage metrics",
            "                           (required, >= the plan selection; never",
            "                           inferred from the plan)",
            "  --results <file>         results JSON output",
            "                           (default: " + DEFAULT_RESULTS + ")",
            "  --metrics <file>         metrics JSON output",
            "                           (default: " + DEFAULT_METRICS + ")",
            "  --repo-root <dir>        repository root for report lookup and module",
            "                           resolution; Maven inherits the JVM working",
            "                           directory, so run from this root (default: .)",
            "  --ground-truth <tp,fp,fn> optional confusion counts for precision/recall",
            "  --history <file>         execution history; orders groups by risk/priority",
            "  --retention <keep,days>  prune --history after the run (both bounds)",
            "  --workers <n>            parallel workers (default 1 = sequential);",
            "                           integration groups keep their resource locks",
            "  --it-workers <n>         integration capacity inside the pool (default 1;",
            "                           DSpace ITs share the test database); unit capacity",
            "                           is --workers minus this and must be positive when",
            "                           the plan has unit tests",
            "  -h, --help               print this help",
            "A repeated option keeps its last value.",
            "Exit codes: 0 every identity DONE (an empty plan exits 0),",
            "            1 any identity not DONE, 2 invalid input, plan or output.");

    /**
     * One identity of the results JSON.
     *
     * @param module         Maven module of the identity
     * @param testClass      fully qualified test class
     * @param state          terminal execution state
     * @param exitCode       Maven exit code, or {@link TestExecutionResult#NO_EXIT_CODE}
     * @param durationMs     measured duration in milliseconds
     * @param failureMessage failure detail for FAILED rows, {@code null} otherwise
     */
    public record ExecutionResultRow(
            String module,
            String testClass,
            ExecutionState state,
            int exitCode,
            long durationMs,
            String failureMessage) {

        public ExecutionResultRow {
            Objects.requireNonNull(module, "module must not be null");
            Objects.requireNonNull(testClass, "testClass must not be null");
            Objects.requireNonNull(state, "state must not be null");
            if (!state.isTerminal()) {
                throw new IllegalArgumentException(
                        "a result row only records finished executions, got " + state);
            }
            if (exitCode < TestExecutionResult.NO_EXIT_CODE) {
                throw new IllegalArgumentException(
                        "exitCode must be >= " + TestExecutionResult.NO_EXIT_CODE);
            }
            if (durationMs < 0) {
                throw new IllegalArgumentException("durationMs must be >= 0");
            }
        }

        static ExecutionResultRow of(TestExecutionResult result) {
            return new ExecutionResultRow(
                    result.identity().module(),
                    result.identity().testClass(),
                    result.state(),
                    result.exitCode(),
                    result.durationMs(),
                    result.failureMessage());
        }
    }

    /** Builds the runner for a repository root; tests inject a fake. */
    private final Function<Path, TestRunner> runnerFactory;

    public ExecuteCommand() {
        this((Function<Path, TestRunner>) MavenTestRunner::new);
    }

    /** Creates a command that always uses the given runner (no Maven). */
    public ExecuteCommand(TestRunner runner) {
        Objects.requireNonNull(runner, "runner must not be null");
        this.runnerFactory = root -> runner;
    }

    ExecuteCommand(Function<Path, TestRunner> runnerFactory) {
        this.runnerFactory = Objects.requireNonNull(runnerFactory, "runnerFactory must not be null");
    }

    /**
     * Runs the command without exiting the JVM.
     *
     * @param args command-line arguments
     * @param out  standard output
     * @param err  standard error
     * @return the process exit code (see the class contract)
     */
    public int run(String[] args, PrintStream out, PrintStream err) {
        Objects.requireNonNull(args, "args must not be null");
        Objects.requireNonNull(out, "out must not be null");
        Objects.requireNonNull(err, "err must not be null");

        try {
            String planFile = null;
            String resultsFile = DEFAULT_RESULTS;
            String metricsFile = DEFAULT_METRICS;
            String repoRoot = ".";
            Integer universe = null;
            String groundTruth = null;
            String historyFile = null;
            String retention = null;
            int workers = 1;
            int itWorkers = 1;

            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "-h", "--help" -> {
                        out.println(USAGE);
                        return EXIT_SUCCESS;
                    }
                    case "--plan" -> planFile = value(args, ++i, arg);
                    case "--results" -> resultsFile = value(args, ++i, arg);
                    case "--metrics" -> metricsFile = value(args, ++i, arg);
                    case "--repo-root" -> repoRoot = value(args, ++i, arg);
                    case "--universe" -> universe = nonNegativeInt(value(args, ++i, arg), arg);
                    case "--ground-truth" -> groundTruth = value(args, ++i, arg);
                    case "--history" -> historyFile = value(args, ++i, arg);
                    case "--retention" -> retention = value(args, ++i, arg);
                    case "--workers" -> workers = positiveInt(value(args, ++i, arg), arg);
                    case "--it-workers" -> itWorkers = nonNegativeInt(value(args, ++i, arg), arg);
                    default -> throw new IllegalArgumentException(
                            arg.startsWith("--")
                                    ? "unknown option: " + arg
                                    : "unexpected argument: " + arg);
                }
            }
            if (planFile == null) {
                throw new IllegalArgumentException("--plan is required");
            }
            if (universe == null) {
                throw new IllegalArgumentException(
                        "--universe is required: the full test universe is never "
                                + "inferred from the plan selection");
            }
            if (retention != null && historyFile == null) {
                throw new IllegalArgumentException("--retention requires --history");
            }
            if (itWorkers > workers) {
                throw new IllegalArgumentException(
                        "--it-workers must not exceed --workers: "
                                + itWorkers + " > " + workers);
            }
            RetentionPolicy retentionPolicy =
                    retention == null ? null : parseRetention(retention);

            ExecutionPlan plan = new PlanSerializer()
                    .deserialize(readPlan(Path.of(planFile)));
            new PlanValidator().validate(plan);
            validateWorkerSplit(plan, workers, itWorkers);

            Path root = Path.of(repoRoot).toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                throw new IllegalArgumentException(
                        "--repo-root is not a directory: " + repoRoot);
            }

            ExecutionOutcome outcome;
            if (historyFile == null) {
                outcome = execute(plan, root, workers, itWorkers);
            } else {
                outcome = executeWithHistory(
                        plan, root, Path.of(historyFile), retentionPolicy,
                        workers, itWorkers, err);
            }
            MetricsReport metrics = new MetricsCollector().collect(
                    plan,
                    outcome.completionOrder(),
                    Map.of(),
                    groundTruth == null ? null : groundTruth(groundTruth),
                    universe);

            Path resultsPath = Path.of(resultsFile);
            Path metricsPath = Path.of(metricsFile);
            writeOutputs(
                    resultsPath,
                    resultsJson(outcome.planOrder()),
                    metricsPath,
                    metrics.toJson() + System.lineSeparator());

            int exitCode = exitCode(outcome.planOrder());
            long notDone = outcome.planOrder().stream()
                    .filter(result -> result.state() != ExecutionState.DONE)
                    .count();
            out.printf(
                    "ExecuteCommand: %d identities, %d not DONE (exit %d); results: %s; metrics: %s%n",
                    outcome.planOrder().size(), notDone, exitCode, resultsPath, metricsPath);
            return exitCode;
        } catch (IllegalArgumentException e) {
            err.println("ExecuteCommand: " + e.getMessage());
            return EXIT_INVALID_INPUT;
        } catch (IOException e) {
            err.println("ExecuteCommand: " + e.getMessage());
            return EXIT_INVALID_INPUT;
        }
    }

    public static void main(String[] args) {
        System.exit(new ExecuteCommand().run(args, System.out, System.err));
    }

    /**
     * Executes every wave in plan order. Remaining waves are only abandoned on
     * interruption (the interrupt flag is preserved); every identity left
     * without a verdict is then reported FAILED, never DONE.
     *
     * <p>Two orders are kept on purpose: {@code planOrder} (the plan's own
     * identity order) feeds the deterministic results JSON and the exit code,
     * while {@code completionOrder} (the order verdicts actually arrived in)
     * feeds the {@code firstFeedbackDuration} metric of {@link MetricsCollector}.
     * Within a wave {@link WaveExecutor} returns results in its deterministic
     * identity order, so that is the finest completion order observable here.</p>
     */
    private ExecutionOutcome execute(
            ExecutionPlan plan, Path repoRoot, int workers, int itWorkers) {
        return execute(plan, repoRoot, null, workers, itWorkers);
    }

    /**
     * Executes the plan, optionally ranking each wave by history. With a
     * {@link TestHistorySource} the wave goes through {@link SpeculativeScheduler}
     * and {@link RiskEnrichmentStage}, so groups run in SPEC §5.3 priority
     * order; without one the plain {@link WaveExecutor} order is kept. Either
     * way every selected identity gets a verdict and failures never
     * short-circuit the remaining waves.
     */
    private ExecutionOutcome execute(
            ExecutionPlan plan,
            Path repoRoot,
            TestHistorySource history,
            int workers,
            int itWorkers) {
        WaveExecutor executor = executorFor(repoRoot, workers, itWorkers);
        SpeculativeScheduler scheduler = history == null
                ? null
                : new SpeculativeScheduler(
                        new CandidateMerger(), executor, new RiskEnrichmentStage(history));
        Map<TestIdentity, TestExecutionResult> byIdentity = new LinkedHashMap<>();
        Map<TestIdentity, TestExecutionResult> completion = new LinkedHashMap<>();
        boolean interrupted = false;
        for (ExecutionWave wave : plan.waves()) {
            List<TestExecutionResult> waveResults;
            try {
                waveResults = scheduler == null
                        ? executor.execute(wave)
                        : scheduler.submitAndDrain(wave);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                interrupted = true;
                break;
            }
            for (TestExecutionResult result : waveResults) {
                completion.merge(result.identity(), result, ExecuteCommand::higherPrecedence);
                byIdentity.merge(result.identity(), result, ExecuteCommand::higherPrecedence);
            }
            if (Thread.currentThread().isInterrupted()) {
                interrupted = true;
                break;
            }
        }

        List<TestExecutionResult> planOrder = new ArrayList<>();
        for (TestIdentity identity : selectedIdentities(plan)) {
            TestExecutionResult result = byIdentity.get(identity);
            if (result == null) {
                result = TestExecutionResult.failed(
                        identity,
                        TestExecutionResult.NO_EXIT_CODE,
                        0L,
                        interrupted
                                ? "not executed: run interrupted"
                                : "not executed: no verdict");
            }
            planOrder.add(result);
        }
        return new ExecutionOutcome(
                List.copyOf(planOrder), List.copyOf(completion.values()));
    }

    /**
     * Rejects a worker split that cannot serve the plan before anything runs.
     * {@link WaveExecutor} validates capacities per wave, which is too late:
     * an earlier wave would already have executed and its results would be
     * discarded by the exit-2 path. The check is skipped for the sequential
     * default, where no pool capacity exists.
     */
    private static void validateWorkerSplit(ExecutionPlan plan, int workers, int itWorkers) {
        if (workers == 1) {
            return;
        }
        if (workers - itWorkers == 0 && needsTestType(plan, TestType.UNIT)) {
            throw new IllegalArgumentException(
                    "--it-workers " + itWorkers
                            + " leaves no unit capacity for a plan with unit tests");
        }
        if (itWorkers == 0 && needsTestType(plan, TestType.INTEGRATION)) {
            throw new IllegalArgumentException(
                    "--it-workers 0 leaves no integration capacity for a plan with "
                            + "integration tests");
        }
    }

    private static boolean needsTestType(ExecutionPlan plan, TestType testType) {
        return plan.waves().stream()
                .flatMap(wave -> wave.candidates().stream())
                .anyMatch(candidate -> candidate.testType() == testType);
    }

    /**
     * Builds the wave executor: the sequential one by default, or a bounded
     * worker pool carrying the production resource model. The pool uses
     * {@link DSpaceIntegrationResourceResolver} for the repository root and a
     * fresh {@link ResourceLockManager}, so integration groups that collide on
     * a database, a target directory or a shared service are serialized even
     * when the pool has capacity for both.
     */
    private WaveExecutor executorFor(Path repoRoot, int workers, int itWorkers) {
        TestRunner runner = runnerFactory.apply(repoRoot);
        if (workers == 1) {
            return new WaveExecutor(runner);
        }
        WorkerPool.Config config =
                new WorkerPool.Config(workers, workers - itWorkers, itWorkers);
        return new WaveExecutor(
                runner,
                config,
                new ResourceLockManager(),
                DSpaceIntegrationResourceResolver.forRepositoryRoot(repoRoot));
    }

    /** Results of one execution in both orders the outputs need. */
    private record ExecutionOutcome(
            List<TestExecutionResult> planOrder,
            List<TestExecutionResult> completionOrder) {
    }

    /**
     * Runs the plan against the history store. History is an optimization:
     * an unusable store, a failed save or a failed close is reported as a
     * warning and never changes the run's verdicts or exit code.
     */
    private ExecutionOutcome executeWithHistory(
            ExecutionPlan plan,
            Path repoRoot,
            Path historyFile,
            RetentionPolicy retentionPolicy,
            int workers,
            int itWorkers,
            PrintStream err) {
        TestHistoryRepository history = openHistoryOrNull(historyFile, err);
        if (history == null) {
            return execute(plan, repoRoot, workers, itWorkers);
        }
        try {
            ExecutionOutcome outcome = execute(plan, repoRoot, history, workers, itWorkers);
            try {
                recordHistory(history, plan, outcome.completionOrder());
                if (retentionPolicy != null) {
                    retentionPolicy.applyTo(history, Instant.now());
                }
            } catch (IllegalStateException e) {
                err.println("ExecuteCommand: !! test history not updated: " + e.getMessage()
                        + " (the run verdicts are unaffected)");
            }
            return outcome;
        } finally {
            try {
                history.close();
            } catch (IllegalStateException e) {
                err.println("ExecuteCommand: !! test history not closed cleanly: "
                        + e.getMessage() + " (the run verdicts are unaffected)");
            }
        }
    }

    /**
     * Reads the plan with a hard size cap: an oversized plan is invalid input
     * (exit 2), never an unbounded allocation.
     */
    private static String readPlan(Path planFile) throws IOException {
        long size = Files.size(planFile);
        if (size > MAX_PLAN_BYTES) {
            throw new IllegalArgumentException(
                    "plan is larger than " + MAX_PLAN_BYTES + " bytes: " + planFile);
        }
        try (InputStream in = Files.newInputStream(planFile)) {
            byte[] bytes = in.readNBytes(MAX_PLAN_BYTES + 1);
            if (bytes.length > MAX_PLAN_BYTES) {
                throw new IllegalArgumentException(
                        "plan is larger than " + MAX_PLAN_BYTES + " bytes: " + planFile);
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /**
     * Writes both outputs through temporary siblings and renames them into
     * place, so a failure never leaves a half-written result/metrics pair: on
     * error the temporaries (and an already renamed results file) are removed.
     */
    private static void writeOutputs(
            Path resultsPath, String resultsJson, Path metricsPath, String metricsJson)
            throws IOException {
        Path resultsTmp = tempSibling(resultsPath);
        Path metricsTmp = null;
        boolean resultsMoved = false;
        try {
            Files.writeString(resultsTmp, resultsJson);
            metricsTmp = tempSibling(metricsPath);
            Files.writeString(metricsTmp, metricsJson);
            Files.move(resultsTmp, resultsPath, StandardCopyOption.REPLACE_EXISTING);
            resultsMoved = true;
            Files.move(metricsTmp, metricsPath, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(resultsTmp);
            deleteQuietly(metricsTmp);
            if (resultsMoved) {
                deleteQuietly(resultsPath);
            }
            throw e;
        }
    }

    /** Creates a temporary file next to the target so the rename stays atomic. */
    private static Path tempSibling(Path target) throws IOException {
        Path absolute = target.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            throw new FileNotFoundException("output directory does not exist: " + parent);
        }
        return Files.createTempFile(parent, "." + absolute.getFileName() + ".", ".tmp");
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // best-effort cleanup: the original failure is the one reported
        }
    }

    private static TestExecutionResult higherPrecedence(
            TestExecutionResult existing, TestExecutionResult incoming) {
        return incoming.state().precedence() > existing.state().precedence()
                ? incoming
                : existing;
    }

    /** Distinct identities of the plan, in plan order. */
    private static Set<TestIdentity> selectedIdentities(ExecutionPlan plan) {
        Set<TestIdentity> identities = new LinkedHashSet<>();
        for (ExecutionWave wave : plan.waves()) {
            for (ExecutionCandidate candidate : wave.candidates()) {
                identities.add(candidate.identity());
            }
        }
        return identities;
    }

    private static int exitCode(List<TestExecutionResult> results) {
        return results.stream().allMatch(result -> result.state() == ExecutionState.DONE)
                ? EXIT_SUCCESS
                : EXIT_EXECUTION_FAILED;
    }

    /** Deterministic results JSON: rows sorted by identity, fixed property order. */
    static String resultsJson(List<TestExecutionResult> results) {
        List<ExecutionResultRow> rows = results.stream()
                .map(ExecutionResultRow::of)
                .sorted(Comparator.comparing(ExecutionResultRow::module)
                        .thenComparing(ExecutionResultRow::testClass))
                .toList();
        try {
            return JSON.writeValueAsString(rows) + System.lineSeparator();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize execution results", e);
        }
    }

    /** Reads the results JSON written by {@link #resultsJson(List)}. */
    static List<ExecutionResultRow> parseResults(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("results JSON must not be blank");
        }
        try {
            List<ExecutionResultRow> rows = JSON.readValue(json, RESULT_ROWS);
            if (rows == null) {
                throw new IllegalArgumentException("results JSON must not be null");
            }
            return rows;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid results JSON", e);
        }
    }

    private static MetricsCollector.GroundTruth groundTruth(String value) {
        String[] parts = value.split(",", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException(
                    "--ground-truth must be <tp>,<fp>,<fn>: " + value);
        }
        try {
            return new MetricsCollector.GroundTruth(
                    Integer.parseInt(parts[0].trim()),
                    Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid --ground-truth: " + value);
        }
    }

    /**
     * Records this run's verdicts in the history store so the next run can rank
     * by them (MF-19). Only identities that actually ran are recorded:
     * {@link ExecutionState#SKIPPED} and the synthesized "not executed"
     * failures are not evidence about the test. {@code completionOrder} is
     * exactly the set of runner verdicts, so it is used instead of the
     * plan-order report. The caller applies retention afterwards, which bounds
     * these rows together with the older ones.
     */
    private static void recordHistory(
            TestHistoryRepository history,
            ExecutionPlan plan,
            List<TestExecutionResult> executed) {
        Map<TestIdentity, TestType> types = new LinkedHashMap<>();
        for (ExecutionWave wave : plan.waves()) {
            for (ExecutionCandidate candidate : wave.candidates()) {
                types.putIfAbsent(candidate.identity(), candidate.testType());
            }
        }
        Instant executedAt = Instant.now();
        long stamp = executedAt.toEpochMilli();
        for (TestExecutionResult result : executed) {
            if (result.state() == ExecutionState.SKIPPED) {
                continue;
            }
            TestType type = types.get(result.identity());
            if (type == null) {
                continue;
            }
            TestIdentity identity = result.identity();
            history.save(new TestExecution(
                    plan.commit() + "-" + stamp + "-" + identity.module() + "-"
                            + identity.testClass(),
                    plan.commit(),
                    identity.module(),
                    identity.testClass(),
                    type,
                    result.state(),
                    result.durationMs(),
                    executedAt));
        }
    }

    /**
     * Opens the history store, degrading instead of failing when the file is
     * unusable (corrupt, newer schema, not a database): history is an
     * optimization, never a gate. The unusable file is moved to
     * {@code <name>.unusable} (one backup, replaced on the next failure) and a
     * fresh store is opened so this run can still record and prune. Returns
     * {@code null} only when even a fresh store cannot be opened.
     */
    private static TestHistoryRepository openHistoryOrNull(Path file, PrintStream err) {
        try {
            return new TestHistoryRepository(file);
        } catch (RuntimeException first) {
            err.println("ExecuteCommand: !! ignoring unusable test history " + file
                    + ": " + first.getMessage());
        }
        backupUnusableHistory(file, err);
        try {
            return new TestHistoryRepository(file);
        } catch (RuntimeException second) {
            err.println("ExecuteCommand: !! cannot open test history " + file
                    + ": " + second.getMessage() + "; continuing without it");
            return null;
        }
    }

    /**
     * Keeps one backup of an unusable store so a human can still inspect it.
     * The backup is written NEXT TO the history directory, never inside it:
     * the CI uploads that directory as the test-history artifact, so a backup
     * inside would be re-downloaded and re-uploaded on every run.
     */
    private static void backupUnusableHistory(Path file, PrintStream err) {
        if (!Files.exists(file)) {
            return;
        }
        Path absolute = file.toAbsolutePath();
        Path parent = absolute.getParent();
        Path backup;
        if (parent == null) {
            backup = absolute.resolveSibling(absolute.getFileName() + ".unusable");
        } else {
            String label = parent.getFileName() == null
                    ? "history" : parent.getFileName().toString();
            backup = parent.resolveSibling(label + "-unusable")
                    .resolve(absolute.getFileName() + ".unusable");
        }
        try {
            Files.createDirectories(backup.getParent());
            Files.move(absolute, backup, StandardCopyOption.REPLACE_EXISTING);
            err.println("ExecuteCommand: unusable test history kept at " + backup);
        } catch (IOException e) {
            err.println("ExecuteCommand: could not keep a backup of " + file
                    + ": " + e.getMessage());
        }
    }

    /** Parses {@code <keepPerTest>,<maxAgeDays>} into a retention policy. */
    private static RetentionPolicy parseRetention(String value) {
        String[] parts = value.split(",", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException(
                    "--retention expects <keep>,<days>: " + value);
        }
        int keep = nonNegativeInt(parts[0], "--retention keep");
        if (keep < 1) {
            throw new IllegalArgumentException("--retention keep must be >= 1: " + value);
        }
        final long days;
        try {
            days = Long.parseLong(parts[1].trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--retention days must be an integer: " + value);
        }
        if (days < 1) {
            throw new IllegalArgumentException("--retention days must be >= 1: " + value);
        }
        try {
            return new RetentionPolicy(keep, Duration.ofDays(days));
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("--retention days is too large: " + value);
        }
    }

    private static int nonNegativeInt(String value, String option) {
        final int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " must be an integer: " + value);
        }
        if (parsed < 0) {
            throw new IllegalArgumentException(option + " must be >= 0: " + value);
        }
        return parsed;
    }

    private static int positiveInt(String value, String option) {
        final int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " must be an integer: " + value);
        }
        if (parsed < 1) {
            throw new IllegalArgumentException(option + " must be >= 1: " + value);
        }
        return parsed;
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException(option + " requires a value");
        }
        return args[index];
    }
}
