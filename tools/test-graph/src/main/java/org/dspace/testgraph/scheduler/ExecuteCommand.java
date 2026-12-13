package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * {@link MavenTestRunner} rooted at {@code --repo-root}, so the Maven commands
 * run from the repository root. Tests inject a fake runner and never start
 * Maven.</p>
 *
 * <p><strong>Outputs.</strong> {@code --results} receives a deterministic JSON
 * array with one row per identity, sorted by {@code (module, testClass)}:
 * {@code module, testClass, state, exitCode, durationMs, failureMessage}.
 * {@code --metrics} receives the {@link MetricsReport} JSON of
 * {@link MetricsCollector}: all SPEC §11 metrics, durations taken from the
 * results, the test universe defaulting to the plan selection (so the ratio is
 * 100% unless {@code --universe} says otherwise), and the ground-truth fields
 * (precision, recall, regression escape rate) only evaluated when
 * {@code --ground-truth <tp>,<fp>,<fn>} is provided.</p>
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
 * ExecuteCommand --plan &lt;file&gt; [--results &lt;file&gt;] [--metrics &lt;file&gt;] \
 *                [--repo-root &lt;dir&gt;] [--universe &lt;n&gt;] [--ground-truth &lt;tp,fp,fn&gt;]
 * </pre>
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

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .build();

    private static final TypeReference<List<ExecutionResultRow>> RESULT_ROWS =
            new TypeReference<>() {
            };

    private static final String USAGE = String.join(
            System.lineSeparator(),
            "Usage: ExecuteCommand --plan <file> [options]",
            "  --plan <file>            serialized ExecutionPlan JSON (required)",
            "  --results <file>         results JSON output",
            "                           (default: " + DEFAULT_RESULTS + ")",
            "  --metrics <file>         metrics JSON output",
            "                           (default: " + DEFAULT_METRICS + ")",
            "  --repo-root <dir>        repository root the Maven runner works in (default: .)",
            "  --universe <n>           full test universe for coverage metrics",
            "                           (default: the plan selection)",
            "  --ground-truth <tp,fp,fn> optional confusion counts for precision/recall",
            "  -h, --help               print this help",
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
                    default -> throw new IllegalArgumentException(
                            arg.startsWith("--")
                                    ? "unknown option: " + arg
                                    : "unexpected argument: " + arg);
                }
            }
            if (planFile == null) {
                throw new IllegalArgumentException("--plan is required");
            }

            ExecutionPlan plan = new PlanSerializer()
                    .deserialize(Files.readString(Path.of(planFile)));
            new PlanValidator().validate(plan);

            Path root = Path.of(repoRoot).toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                throw new IllegalArgumentException(
                        "--repo-root is not a directory: " + repoRoot);
            }

            List<TestExecutionResult> results = execute(plan, root);
            int selectedTests = selectedIdentities(plan).size();
            MetricsReport metrics = new MetricsCollector().collect(
                    plan,
                    results,
                    Map.of(),
                    groundTruth == null ? null : groundTruth(groundTruth),
                    universe == null ? selectedTests : universe);

            Path resultsPath = Path.of(resultsFile);
            Path metricsPath = Path.of(metricsFile);
            Files.writeString(resultsPath, resultsJson(results));
            Files.writeString(metricsPath, metrics.toJson() + System.lineSeparator());

            int exitCode = exitCode(results);
            long notDone = results.stream()
                    .filter(result -> result.state() != ExecutionState.DONE)
                    .count();
            out.printf(
                    "ExecuteCommand: %d identities, %d not DONE (exit %d); results: %s; metrics: %s%n",
                    results.size(), notDone, exitCode, resultsPath, metricsPath);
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
     */
    private List<TestExecutionResult> execute(ExecutionPlan plan, Path repoRoot) {
        WaveExecutor executor = new WaveExecutor(runnerFactory.apply(repoRoot));
        Map<TestIdentity, TestExecutionResult> byIdentity = new LinkedHashMap<>();
        boolean interrupted = false;
        for (ExecutionWave wave : plan.waves()) {
            for (TestExecutionResult result : executor.execute(wave)) {
                byIdentity.merge(result.identity(), result, ExecuteCommand::higherPrecedence);
            }
            if (Thread.currentThread().isInterrupted()) {
                interrupted = true;
                break;
            }
        }

        List<TestExecutionResult> results = new ArrayList<>();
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
            results.add(result);
        }
        return List.copyOf(results);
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

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException(option + " requires a value");
        }
        return args[index];
    }
}
