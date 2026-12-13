package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure comparison between a selective run and the full-suite reference run.
 *
 * <p><strong>False negatives.</strong> A false negative is a test that fails in
 * the full run but was skipped or not selected by the selective plan (SPEC
 * §11). A test that was selected and passed in the selective run while failing
 * in the full run is deliberately not counted here: it is not a selection
 * defect, it is a disagreement between two executions of the same test, and it
 * shows up as a flaky candidate instead.</p>
 *
 * <p><strong>Root-cause taxonomy.</strong> Every false negative is classified
 * as:</p>
 * <ul>
 *   <li>{@link FalseNegativeCategory#FLAKY} when a rerun passed: the test is
 *       unstable and is excluded from recall;</li>
 *   <li>{@link FalseNegativeCategory#INFRASTRUCTURE} when the recorded cause
 *       points at the environment;</li>
 *   <li>{@link FalseNegativeCategory#MISSED_DEPENDENCY} when the recorded cause
 *       points at a missing graph edge: this is a selection defect;</li>
 *   <li>{@link FalseNegativeCategory#UNEXPLAINED} when there is no evidence
 *       yet. Unexplained false negatives are blockers by definition: they
 *       cannot be excused before a cause is recorded.</li>
 * </ul>
 *
 * <p>Classification precedence is rerun-pass, then recorded cause, then
 * unexplained: a flaky pass is evidence that overrides a hand-recorded cause,
 * while a failed rerun leaves the recorded cause (or the unexplained default)
 * in place. A recorded {@link FalseNegativeCategory#FLAKY} is accepted only
 * together with a passing rerun: without that evidence the failure stays
 * unexplained, because a hand-written "flaky" must not excuse a real miss.</p>
 *
 * <p><strong>Retry policy.</strong> Rows of the selective run are combined with
 * the canonical {@link ExecutionState#merge(ExecutionState)} precedence, with
 * one explicit exception: a {@link ExecutionState#DONE} row supersedes earlier
 * rows, because a passing retry is the final outcome of that test. Without a
 * passing retry the canonical order applies ({@code FAILED > SKIPPED > DONE}),
 * so a later skip never masks an earlier failure. Rerun rows are evidence only:
 * one pass marks the failure flaky, and a failed rerun proves nothing.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ShadowComparison {

    /** Root-cause taxonomy of a false negative. */
    public enum FalseNegativeCategory {
        FLAKY,
        INFRASTRUCTURE,
        MISSED_DEPENDENCY,
        UNEXPLAINED
    }

    /**
     * One full-suite failure that the selective run did not catch.
     *
     * @param identity the test identity
     * @param category the recorded or inferred cause
     * @param detail   a short human-readable explanation, never null
     */
    public record FalseNegative(
            TestIdentity identity, FalseNegativeCategory category, String detail) {

        public FalseNegative {
            if (identity == null || category == null || detail == null) {
                throw new IllegalArgumentException(
                        "identity, category and detail must not be null");
            }
        }
    }

    /**
     * Validation summary of one shadow run.
     *
     * @param falseNegatives      full-suite failures missed by the selective run
     * @param fullSuiteFailures   distinct tests that failed in the full run
     * @param confirmedFailures   full-suite failures also failed by the selective run
     * @param unreproducedFailures full-suite failures the selective run passed
     * @param selectiveOnlyFailures selective failures that passed in the full run
     * @param flakyConfirmedFailures confirmed failures that passed on rerun: flaky
     *                            true positives, excluded from recall by protocol §2
     * @param rerunCoveredFailures full-suite failures with at least one rerun row
     */
    public record Report(
            List<FalseNegative> falseNegatives,
            int fullSuiteFailures,
            int confirmedFailures,
            int unreproducedFailures,
            int selectiveOnlyFailures,
            int flakyConfirmedFailures,
            int rerunCoveredFailures) {

        public Report {
            if (falseNegatives == null) {
                throw new IllegalArgumentException("falseNegatives must not be null");
            }
            if (fullSuiteFailures < 0
                    || confirmedFailures < 0
                    || unreproducedFailures < 0
                    || selectiveOnlyFailures < 0
                    || flakyConfirmedFailures < 0
                    || rerunCoveredFailures < 0) {
                throw new IllegalArgumentException("counts must be >= 0");
            }
            if (confirmedFailures + unreproducedFailures + falseNegatives.size()
                    != fullSuiteFailures) {
                throw new IllegalArgumentException(
                        "fullSuiteFailures must equal confirmedFailures + "
                                + "unreproducedFailures + false negatives");
            }
            if (flakyConfirmedFailures > confirmedFailures) {
                throw new IllegalArgumentException(
                        "flakyConfirmedFailures must not exceed confirmedFailures");
            }
            if (rerunCoveredFailures > fullSuiteFailures) {
                throw new IllegalArgumentException(
                        "rerunCoveredFailures must not exceed fullSuiteFailures");
            }
            falseNegatives = List.copyOf(falseNegatives);
        }

        /**
         * Confirmed failures that count for recall: true positives minus the
         * ones excluded as flaky. Protocol §2 excludes every failure that
         * passes on rerun, caught or missed.
         */
        public int recallConfirmedFailures() {
            return confirmedFailures - flakyConfirmedFailures;
        }

        /**
         * True when every full-suite failure has at least one rerun row, so
         * the flaky exclusion is backed by evidence (vacuously true with no
         * failure).
         */
        public boolean rerunEvidenceComplete() {
            return rerunCoveredFailures == fullSuiteFailures;
        }

        /** Number of false negatives with the given category. */
        public long count(FalseNegativeCategory category) {
            return falseNegatives.stream()
                    .filter(falseNegative -> falseNegative.category() == category)
                    .count();
        }

        /**
         * True when no false negative lacks a recorded cause. Purely flaky,
         * infrastructure and missed-dependency cases are explained.
         */
        public boolean zeroUnexplainedFalseNegatives() {
            return count(FalseNegativeCategory.UNEXPLAINED) == 0;
        }

        /**
         * True when there is at least one selection defect: an unexplained
         * false negative or a confirmed missed dependency.
         */
        public boolean hasSelectionDefects() {
            return count(FalseNegativeCategory.UNEXPLAINED) > 0
                    || count(FalseNegativeCategory.MISSED_DEPENDENCY) > 0;
        }

        /**
         * DoD rule: any unexplained false negative, or any missed dependency,
         * blocks validating the selector.
         */
        public boolean blocking() {
            return hasSelectionDefects();
        }
    }

    private ShadowComparison() {
        // utility class
    }

    /**
     * Compares without rerun evidence: every missed failure is unexplained.
     */
    public static Report compare(
            List<TestExecutionResult> selectiveResults,
            List<TestExecutionResult> fullResults) {
        return compare(selectiveResults, fullResults, List.of(), Map.of());
    }

    /**
     * Compares using rerun evidence to separate flaky failures.
     */
    public static Report compare(
            List<TestExecutionResult> selectiveResults,
            List<TestExecutionResult> fullResults,
            List<TestExecutionResult> rerunResults) {
        return compare(selectiveResults, fullResults, rerunResults, Map.of());
    }

    /**
     * Compares the selective run against the full-suite reference.
     *
     * @param selectiveResults  results of the selective run
     * @param fullResults       results of the full-suite run (ground truth)
     * @param rerunResults      reruns of the missed failures, to detect flakiness
     * @param recordedCauses    manually recorded root causes; may omit tests
     * @return the validation summary
     * @throws IllegalArgumentException when a list or element is null
     */
    public static Report compare(
            List<TestExecutionResult> selectiveResults,
            List<TestExecutionResult> fullResults,
            List<TestExecutionResult> rerunResults,
            Map<TestIdentity, FalseNegativeCategory> recordedCauses) {
        requireResults(selectiveResults, "selectiveResults");
        requireResults(fullResults, "fullResults");
        requireResults(rerunResults, "rerunResults");
        if (recordedCauses == null) {
            throw new IllegalArgumentException("recordedCauses must not be null");
        }
        recordedCauses.forEach((identity, category) -> {
            if (identity == null || category == null) {
                throw new IllegalArgumentException(
                        "recordedCauses must not contain null keys or values");
            }
        });

        Map<TestIdentity, ExecutionState> selectiveStates = mergeSelectiveStates(selectiveResults);
        Set<TestIdentity> rerunPasses = rerunPasses(rerunResults);
        Set<TestIdentity> rerunSeen = rerunSeen(rerunResults);
        Set<TestIdentity> fullFailures = failingIdentities(fullResults);

        List<FalseNegative> falseNegatives = new ArrayList<>();
        int confirmedFailures = 0;
        int flakyConfirmedFailures = 0;
        int unreproducedFailures = 0;
        int rerunCoveredFailures = 0;
        for (TestIdentity identity : fullFailures) {
            if (rerunSeen.contains(identity)) {
                rerunCoveredFailures++;
            }
            ExecutionState selectiveState = selectiveStates.get(identity);
            if (selectiveState == ExecutionState.FAILED) {
                confirmedFailures++;
                if (rerunPasses.contains(identity)) {
                    // A caught failure that passes on rerun is flaky too: the
                    // protocol excludes it from recall, caught or missed.
                    flakyConfirmedFailures++;
                }
            } else if (selectiveState == ExecutionState.DONE) {
                unreproducedFailures++;
            } else {
                falseNegatives.add(classify(
                        identity, rerunPasses.contains(identity), recordedCauses.get(identity)));
            }
        }
        falseNegatives.sort(Comparator.comparing(FalseNegative::identity));

        int selectiveOnlyFailures = 0;
        for (Map.Entry<TestIdentity, ExecutionState> entry : selectiveStates.entrySet()) {
            if (entry.getValue() == ExecutionState.FAILED
                    && !fullFailures.contains(entry.getKey())) {
                selectiveOnlyFailures++;
            }
        }

        return new Report(
                falseNegatives,
                fullFailures.size(),
                confirmedFailures,
                unreproducedFailures,
                selectiveOnlyFailures,
                flakyConfirmedFailures,
                rerunCoveredFailures);
    }

    private static FalseNegative classify(
            TestIdentity identity,
            boolean rerunPassed,
            FalseNegativeCategory recordedCause) {
        if (rerunPassed) {
            return new FalseNegative(identity, FalseNegativeCategory.FLAKY, "passed on rerun");
        }
        if (recordedCause != null && recordedCause != FalseNegativeCategory.FLAKY) {
            return new FalseNegative(identity, recordedCause, "recorded root cause");
        }
        String detail = recordedCause == FalseNegativeCategory.FLAKY
                ? "recorded FLAKY without a passing rerun"
                : "no root cause recorded";
        return new FalseNegative(identity, FalseNegativeCategory.UNEXPLAINED, detail);
    }

    /**
     * Selective-run retry policy: rows are combined with the canonical
     * {@link ExecutionState#merge(ExecutionState)} precedence, except that a
     * {@link ExecutionState#DONE} row supersedes any earlier row. A passing
     * retry is the final outcome and must not stay a confirmed failure; a
     * failed or skipped row keeps the canonical precedence.
     */
    private static Map<TestIdentity, ExecutionState> mergeSelectiveStates(
            List<TestExecutionResult> results) {
        Map<TestIdentity, ExecutionState> states = new LinkedHashMap<>();
        for (TestExecutionResult result : results) {
            ExecutionState previous = states.get(result.identity());
            ExecutionState next = result.state();
            if (previous == null || next == ExecutionState.DONE) {
                states.put(result.identity(), next);
            } else {
                states.put(result.identity(), previous.merge(next));
            }
        }
        return states;
    }

    /**
     * Full-suite ground truth: canonical precedence per identity, so a failure
     * is never masked by a later pass or skip.
     */
    private static Set<TestIdentity> failingIdentities(List<TestExecutionResult> results) {
        Map<TestIdentity, ExecutionState> states = new LinkedHashMap<>();
        for (TestExecutionResult result : results) {
            states.merge(result.identity(), result.state(), ExecutionState::merge);
        }
        Set<TestIdentity> failures = new LinkedHashSet<>();
        states.forEach((identity, state) -> {
            if (state == ExecutionState.FAILED) {
                failures.add(identity);
            }
        });
        return failures;
    }

    /**
     * Rerun evidence: only a {@link ExecutionState#DONE} rerun proves
     * flakiness, and one pass is enough (the protocol reruns up to twice and
     * classifies on the first pass). A failed rerun proves nothing.
     */
    private static Set<TestIdentity> rerunPasses(List<TestExecutionResult> rerunResults) {
        Set<TestIdentity> passes = new LinkedHashSet<>();
        for (TestExecutionResult result : rerunResults) {
            if (result.state() == ExecutionState.DONE) {
                passes.add(result.identity());
            }
        }
        return passes;
    }

    /** Every identity with at least one rerun row, whatever its outcome. */
    private static Set<TestIdentity> rerunSeen(List<TestExecutionResult> rerunResults) {
        Set<TestIdentity> seen = new LinkedHashSet<>();
        for (TestExecutionResult result : rerunResults) {
            seen.add(result.identity());
        }
        return seen;
    }

    private static void requireResults(List<TestExecutionResult> results, String name) {
        if (results == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
        for (TestExecutionResult result : results) {
            if (result == null) {
                throw new IllegalArgumentException(name + " must not contain null elements");
            }
        }
    }
}
