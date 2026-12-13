package org.dspace.testgraph.scheduler;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Entry point that turns an existing TestGraph selection into a validated,
 * serialized {@link ExecutionPlan}.
 *
 * <p>A selection is a list of {@link Selection} rows: one module with its unit
 * and integration test classes. Each side is a comma-separated list of fully
 * qualified class names, exactly the shape of the
 * {@code ut-fqcn.csv}/{@code it-fqcn.csv} sidecars written by
 * {@code affected.sh}. On the command line a side is</p>
 *
 * <ul>
 *   <li>{@code -} for no tests,</li>
 *   <li>{@code @<file>} to read the CSV from a file, or</li>
 *   <li>the literal CSV text.</li>
 * </ul>
 *
 * <p>The plan is built by {@link ExecutionPlanBuilder} (which validates it with
 * {@link PlanValidator}) and rendered by {@link PlanSerializer}, so the output
 * is deterministic JSON. The command is a pure adapter: it does not decide what
 * is affected and never runs tests.</p>
 *
 * <pre>
 * PlanCommand --commit &lt;sha&gt; --index-version &lt;sha256:...&gt; \
 *             [--base &lt;sha&gt;] [--fallback &lt;reason&gt;] \
 *             [--selection &lt;module&gt;:&lt;ut&gt;:&lt;it&gt;]... [--out &lt;file&gt;]
 * </pre>
 *
 * <p>Exit codes: {@code 0} success, {@code 2} invalid input (usage, malformed
 * selection, unreadable selection file, invalid plan), {@code 1} failure while
 * writing the output file.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class PlanCommand {

    private static final String USAGE = String.join(
            System.lineSeparator(),
            "Usage: PlanCommand --commit <sha> --index-version <sha256:...> [options]",
            "  --commit <sha>       commit the plan is generated for (required)",
            "  --index-version <v>  impact-index content hash, sha256:<64 hex> (required)",
            "  --base <sha>         base commit the selection was computed against",
            "  --fallback <reason>  NONE | GRAPH_UNAVAILABLE | GLOBAL_CONFIG_CHANGED",
            "  --selection <spec>   <module>:<ut>:<it>; each side is '-' for none,",
            "                       '@<file>' for FQCN CSV files, or literal FQCN CSV",
            "  --out <file>         write the plan JSON to a file instead of stdout",
            "  -h, --help           print this help");

    /**
     * A Java binary class name: a simple name or a package-qualified FQCN, with
     * {@code $} allowed for nested classes.
     */
    private static final Pattern TEST_CLASS_NAME =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z0-9_$]+)*");

    private PlanCommand() {
    }

    /**
     * One module selection: the module directory name plus the unit and
     * integration FQCN CSV lists ({@code ""} for none).
     */
    public record Selection(String module, String unitCsv, String integrationCsv) {

        public Selection {
            Objects.requireNonNull(module, "module must not be null");
            if (module.isBlank()) {
                throw new IllegalArgumentException("module must not be blank");
            }
            module = module.trim();
            unitCsv = unitCsv == null ? "" : unitCsv;
            integrationCsv = integrationCsv == null ? "" : integrationCsv;
        }
    }

    /**
     * Builds and validates the plan for the given selection.
     *
     * @param selections     module selections; may be empty
     * @param commit         commit the plan is generated for
     * @param baseSha        base commit, may be {@code null}
     * @param indexVersion   impact-index content hash ({@code sha256:<64 hex>})
     * @param fallbackReason fallback reason, {@code null} means
     *                       {@link FallbackReason#NONE}
     * @return the validated plan
     * @throws IllegalArgumentException when the selection, commit or index
     *                                  version is invalid
     */
    public static ExecutionPlan buildPlan(
            List<Selection> selections,
            String commit,
            String baseSha,
            String indexVersion,
            FallbackReason fallbackReason) {
        Objects.requireNonNull(selections, "selections must not be null");

        ExecutionPlanBuilder builder = new ExecutionPlanBuilder()
                .commit(commit)
                .baseSha(baseSha)
                .indexVersion(indexVersion)
                .fallbackReason(fallbackReason == null ? FallbackReason.NONE : fallbackReason);
        for (Selection selection : selections) {
            Objects.requireNonNull(selection, "selection must not be null");
            builder.addCsv(TestType.UNIT, selection.module(), validated(selection.unitCsv()));
            builder.addCsv(TestType.INTEGRATION, selection.module(), validated(selection.integrationCsv()));
        }
        return builder.build();
    }

    /**
     * Runs the command without exiting the JVM.
     *
     * @param args command-line arguments
     * @param out  standard output
     * @param err  standard error
     * @return the process exit code
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Objects.requireNonNull(args, "args must not be null");
        Objects.requireNonNull(out, "out must not be null");
        Objects.requireNonNull(err, "err must not be null");

        try {
            String commit = null;
            String baseSha = null;
            String indexVersion = null;
            String outFile = null;
            FallbackReason fallback = FallbackReason.NONE;
            List<Selection> selections = new ArrayList<>();

            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "-h", "--help" -> {
                        out.println(USAGE);
                        return 0;
                    }
                    case "--commit" -> commit = value(args, ++i, arg);
                    case "--base" -> baseSha = value(args, ++i, arg);
                    case "--index-version" -> indexVersion = value(args, ++i, arg);
                    case "--fallback" -> fallback = fallback(value(args, ++i, arg));
                    case "--selection" -> selections.add(selection(value(args, ++i, arg)));
                    case "--out" -> outFile = value(args, ++i, arg);
                    default -> throw new IllegalArgumentException(
                            arg.startsWith("--")
                                    ? "unknown option: " + arg
                                    : "unexpected argument: " + arg);
                }
            }

            ExecutionPlan plan = buildPlan(selections, commit, baseSha, indexVersion, fallback);
            String json = new PlanSerializer().serialize(plan);
            if (outFile == null) {
                out.println(json);
            } else {
                // A write failure is an output failure (exit 1), not invalid
                // input (exit 2): the plan was built and validated, only
                // persisting it failed (see the exit-code contract above).
                try {
                    Files.writeString(Path.of(outFile), json + System.lineSeparator());
                } catch (IOException e) {
                    err.println("PlanCommand: cannot write " + outFile + ": " + e.getMessage());
                    return 1;
                }
            }
            return 0;
        } catch (IllegalArgumentException e) {
            err.println("PlanCommand: " + e.getMessage());
            err.println(USAGE);
            return 2;
        } catch (IOException e) {
            // Only selection @file reads reach here: unreadable input = usage.
            err.println("PlanCommand: " + e.getMessage());
            return 2;
        }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException(option + " requires a value");
        }
        return args[index];
    }

    private static FallbackReason fallback(String name) {
        try {
            return FallbackReason.valueOf(name.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid --fallback: " + name);
        }
    }

    private static Selection selection(String spec) throws IOException {
        String[] parts = spec.split(":", 3);
        if (parts.length != 3) {
            throw new IllegalArgumentException(
                    "--selection must be <module>:<ut>:<it>: " + spec);
        }
        return new Selection(parts[0], csv(parts[1]), csv(parts[2]));
    }

    /**
     * Resolves one CSV side: {@code -} is empty, {@code @file} is read (lines
     * joined with commas), anything else is the literal CSV.
     */
    private static String csv(String spec) throws IOException {
        String value = spec.trim();
        if (value.isEmpty() || value.equals("-")) {
            return "";
        }
        if (!value.startsWith("@")) {
            return value;
        }
        String file = value.substring(1);
        if (file.isEmpty()) {
            throw new IllegalArgumentException("empty @file selection");
        }
        String content = Files.readString(Path.of(file));
        return String.join(
                ",",
                content.lines()
                        .map(String::trim)
                        .filter(line -> !line.isEmpty())
                        .toList());
    }

    /**
     * Validates every FQCN in a CSV list and returns it unchanged.
     */
    private static String validated(String csv) {
        for (String token : csv.split(",")) {
            String testClass = token.trim();
            if (testClass.isEmpty()) {
                continue;
            }
            if (!TEST_CLASS_NAME.matcher(testClass).matches()) {
                throw new IllegalArgumentException(
                        "invalid test class name in selection: '" + testClass + "'");
            }
        }
        return csv;
    }
}
