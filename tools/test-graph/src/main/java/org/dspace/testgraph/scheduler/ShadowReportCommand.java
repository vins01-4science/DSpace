package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.dspace.testgraph.scheduler.ExecuteCommand.ExecutionResultRow;
import org.dspace.testgraph.scheduler.ShadowComparison.FalseNegativeCategory;

/**
 * CLI that turns a selective run and a full-suite reference run into a shadow
 * validation report.
 *
 * <p>The two results files use the schema written by {@link ExecuteCommand}
 * ({@code [{module, testClass, state, exitCode, durationMs, failureMessage}]}),
 * so the selective artifact is consumed as-is and the full reference just has
 * to be recorded in the same shape. Rerun evidence is optional and repeatable,
 * and recorded root causes are an optional JSON object
 * {@code {"module:testClass": "FLAKY|INFRASTRUCTURE|MISSED_DEPENDENCY|UNEXPLAINED"}}.
 * The comparison and the recall bound are computed by {@link ReplayHarness}.</p>
 *
 * <p><strong>Corpus context.</strong> With {@code --manifest} the replay is
 * matched to one manifest entry: the only entry when {@code --commit} is
 * omitted, otherwise the entry with that commit. Without a manifest the replay
 * is a live shadow run labelled by {@code --commit} (default {@code unknown})
 * and the report carries the {@link ReplayHarness#NO_MANIFEST} sentinel.</p>
 *
 * <p><strong>Outputs.</strong> The report JSON goes to {@code --out} (default
 * stdout) and the human-readable recall summary goes to {@code --summary}, or
 * to stdout when the JSON went to a file, or to stderr when both would share
 * stdout: the summary never mixes with the JSON on the same stream.</p>
 *
 * <p><strong>Exit codes.</strong> {@code 0} no unexplained false negative,
 * {@code 1} at least one unexplained false negative, {@code 2} invalid input
 * or output (usage error, unreadable or invalid JSON, manifest mismatch,
 * unwritable output). Note that a missed-dependency false negative does not
 * change the exit code - it is explained - but it does block the published
 * bound, which the report makes explicit.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ShadowReportCommand {

    /** No unexplained false negative. */
    public static final int EXIT_SUCCESS = 0;

    /** At least one unexplained false negative. */
    public static final int EXIT_UNEXPLAINED_FALSE_NEGATIVES = 1;

    /** Usage error, unreadable/invalid input or unwritable output. */
    public static final int EXIT_INVALID_INPUT = 2;

    /** Commit label of a live replay that did not provide one. */
    static final String UNKNOWN_COMMIT = "unknown";

    private static final ObjectMapper JSON = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private static final TypeReference<Map<String, String>> CAUSES = new TypeReference<>() {
    };

    private static final String USAGE = String.join(
            System.lineSeparator(),
            "Usage: ShadowReportCommand --selective <file> --full <file> [options]",
            "  --selective <file>  results JSON of the selective run (ExecuteCommand output)",
            "  --full <file>       results JSON of the full reference suite (same schema)",
            "  --rerun <file>      rerun evidence, repeatable",
            "  --causes <file>     recorded root causes: {\"module:testClass\": \"CATEGORY\"}",
            "  --manifest <file>   CorpusManifest of the replay corpus",
            "  --commit <sha>      replay commit; selects the manifest entry when a",
            "                      manifest is given (default: the only entry)",
            "  --out <file>        report JSON output (default: stdout)",
            "  --summary <file>    summary output (default: stdout, or stderr when the",
            "                      JSON goes to stdout)",
            "  -h, --help          print this help",
            "Exit codes: 0 no unexplained false negative,",
            "            1 any unexplained false negative, 2 invalid input or output.");

    private ShadowReportCommand() {
    }

    /**
     * Runs the command without exiting the JVM.
     *
     * @param args command-line arguments
     * @param out  standard output
     * @param err  standard error
     * @return the process exit code (see the class contract)
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Objects.requireNonNull(args, "args must not be null");
        Objects.requireNonNull(out, "out must not be null");
        Objects.requireNonNull(err, "err must not be null");

        try {
            String selectiveFile = null;
            String fullFile = null;
            String causesFile = null;
            String manifestFile = null;
            String commit = null;
            String outFile = null;
            String summaryFile = null;
            List<String> rerunFiles = new ArrayList<>();

            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "-h", "--help" -> {
                        out.println(USAGE);
                        return EXIT_SUCCESS;
                    }
                    case "--selective" -> selectiveFile = value(args, ++i, arg);
                    case "--full" -> fullFile = value(args, ++i, arg);
                    case "--rerun" -> rerunFiles.add(value(args, ++i, arg));
                    case "--causes" -> causesFile = value(args, ++i, arg);
                    case "--manifest" -> manifestFile = value(args, ++i, arg);
                    case "--commit" -> commit = value(args, ++i, arg);
                    case "--out" -> outFile = value(args, ++i, arg);
                    case "--summary" -> summaryFile = value(args, ++i, arg);
                    default -> throw new IllegalArgumentException(
                            arg.startsWith("--")
                                    ? "unknown option: " + arg
                                    : "unexpected argument: " + arg);
                }
            }
            if (selectiveFile == null) {
                throw new IllegalArgumentException("--selective is required");
            }
            if (fullFile == null) {
                throw new IllegalArgumentException("--full is required");
            }

            CorpusManifest manifest = manifestFile == null
                    ? null
                    : CorpusManifest.load(Path.of(manifestFile));
            CorpusManifest.CorpusEntry corpusEntry = corpusEntry(manifest, commit);
            ReplayHarness.ReplayEntry entry = new ReplayHarness.ReplayEntry(
                    corpusEntry,
                    readResults(Path.of(selectiveFile)),
                    readResults(Path.of(fullFile)),
                    readAllResults(rerunFiles),
                    causesFile == null ? Map.of() : readCauses(Path.of(causesFile)));

            ReplayHarness harness = new ReplayHarness();
            ReplayHarness.CorpusReport report = manifest == null
                    ? harness.replayWithoutManifest(List.of(entry))
                    : harness.replayPartial(manifest, List.of(entry));

            if (outFile == null) {
                out.println(report.toJson());
                if (summaryFile == null) {
                    err.println(summary(report));
                } else {
                    write(summaryFile, summary(report));
                }
            } else {
                write(outFile, report.toJson());
                if (summaryFile == null) {
                    out.println(summary(report));
                } else {
                    write(summaryFile, summary(report));
                }
            }
            return report.recall().zeroUnexplainedFalseNegatives()
                    ? EXIT_SUCCESS
                    : EXIT_UNEXPLAINED_FALSE_NEGATIVES;
        } catch (IllegalArgumentException e) {
            err.println("ShadowReportCommand: " + e.getMessage());
            err.println(USAGE);
            return EXIT_INVALID_INPUT;
        } catch (IOException e) {
            err.println("ShadowReportCommand: " + e.getMessage());
            return EXIT_INVALID_INPUT;
        }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /**
     * Resolves the replay entry: the manifest entry matching {@code commit},
     * the only manifest entry when no commit is given, or a live-replay label
     * when there is no manifest.
     */
    private static CorpusManifest.CorpusEntry corpusEntry(
            CorpusManifest manifest, String commit) {
        if (manifest == null) {
            String label = commit == null ? UNKNOWN_COMMIT : commit;
            // Results files carry no commit metadata: without a manifest the
            // merge instant is unknown and the epoch is the honest placeholder.
            return new CorpusManifest.CorpusEntry(label, null, Instant.EPOCH.toString());
        }
        if (commit != null) {
            String wanted = commit.trim().toLowerCase(Locale.ROOT);
            for (CorpusManifest.CorpusEntry entry : manifest.entries()) {
                if (entry.commit().equals(wanted)) {
                    return entry;
                }
            }
            throw new IllegalArgumentException(
                    "commit " + commit + " is not in the corpus manifest");
        }
        if (manifest.entries().size() != 1) {
            throw new IllegalArgumentException(
                    "--commit is required when the corpus manifest has "
                            + manifest.entries().size() + " entries");
        }
        return manifest.entries().get(0);
    }

    /** Reads one ExecuteCommand results file into terminal results. */
    private static List<TestExecutionResult> readResults(Path path) throws IOException {
        List<ExecutionResultRow> rows = ExecuteCommand.parseResults(Files.readString(path));
        List<TestExecutionResult> results = new ArrayList<>(rows.size());
        for (ExecutionResultRow row : rows) {
            results.add(new TestExecutionResult(
                    new TestIdentity(row.module(), row.testClass()),
                    row.state(),
                    row.exitCode(),
                    row.durationMs(),
                    row.failureMessage()));
        }
        return results;
    }

    private static List<TestExecutionResult> readAllResults(List<String> files) throws IOException {
        List<TestExecutionResult> results = new ArrayList<>();
        for (String file : files) {
            results.addAll(readResults(Path.of(file)));
        }
        return results;
    }

    /** Reads recorded root causes keyed by {@code module:testClass}. */
    private static Map<TestIdentity, FalseNegativeCategory> readCauses(Path path)
            throws IOException {
        Map<String, String> raw;
        try {
            raw = JSON.readValue(Files.readString(path), CAUSES);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid causes JSON: " + path, e);
        }
        if (raw == null) {
            throw new IllegalArgumentException("Causes JSON must not be null: " + path);
        }
        Map<TestIdentity, FalseNegativeCategory> causes = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String key = entry.getKey();
            int separator = key.indexOf(':');
            if (separator <= 0 || separator == key.length() - 1) {
                throw new IllegalArgumentException(
                        "invalid cause key (want module:testClass): " + key);
            }
            TestIdentity identity = new TestIdentity(
                    key.substring(0, separator), key.substring(separator + 1));
            try {
                causes.put(identity, FalseNegativeCategory.valueOf(
                        entry.getValue().trim().toUpperCase(Locale.ROOT)));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(
                        "invalid false-negative category for " + key + ": " + entry.getValue());
            }
        }
        return causes;
    }

    private static String summary(ReplayHarness.CorpusReport report) {
        ReplayHarness.RecallSummary recall = report.recall();
        Map<FalseNegativeCategory, Integer> counts = recall.falseNegatives();
        return String.join(
                System.lineSeparator(),
                "shadow replay: " + report.replays()
                        + (report.replays() == 1 ? " entry" : " entries"),
                "corpus manifest: " + report.corpusManifestSha256(),
                String.format(
                        Locale.ROOT,
                        "failure events: %d (caught %d, missed %d)",
                        recall.failureEvents(),
                        recall.caughtFailureEvents(),
                        recall.failureEvents() - recall.caughtFailureEvents()),
                String.format(
                        Locale.ROOT,
                        "recall: %.6f (95%% CP lower bound %.6f, rule of three %.6f)",
                        recall.recallPointEstimate(),
                        recall.recallLowerBound95(),
                        recall.ruleOfThreeApproximation()),
                "flaky excluded: " + recall.flakyExcluded(),
                String.format(
                        Locale.ROOT,
                        "false negatives: flaky=%d infrastructure=%d "
                                + "missedDependency=%d unexplained=%d",
                        counts.get(FalseNegativeCategory.FLAKY),
                        counts.get(FalseNegativeCategory.INFRASTRUCTURE),
                        counts.get(FalseNegativeCategory.MISSED_DEPENDENCY),
                        counts.get(FalseNegativeCategory.UNEXPLAINED)),
                "required failure events for the bound: " + recall.requiredFailureEvents(),
                "minimum corpus size met: " + recall.minimumCorpusSizeMet(),
                String.format(
                        Locale.ROOT,
                        "bound (>= %.2f): %s",
                        ReplayHarness.TARGET_RECALL,
                        recall.boundMet() ? "met" : "not met"),
                "publication: " + recall.publication());
    }

    private static void write(String file, String content) throws IOException {
        Files.writeString(Path.of(file), content + System.lineSeparator());
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException(option + " requires a value");
        }
        return args[index];
    }
}
