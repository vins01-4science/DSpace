package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
 * in place.</p>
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
     */
    public record Report(
            List<FalseNegative> falseNegatives,
            int fullSuiteFailures,
            int confirmedFailures,
            int unreproducedFailures,
            int selectiveOnlyFailures) {

        public Report {
            if (falseNegatives == null) {
                throw new IllegalArgumentException("falseNegatives must not be null");
            }
            if (fullSuiteFailures < 0
                    || confirmedFailures < 0
                    || unreproducedFailures < 0
                    || selectiveOnlyFailures < 0) {
                throw new IllegalArgumentException("counts must be >= 0");
            }
            if (confirmedFailures + unreproducedFailures + falseNegatives.size()
                    != fullSuiteFailures) {
                throw new IllegalArgumentException(
                        "fullSuiteFailures must equal confirmedFailures + "
                                + "unreproducedFailures + false negatives");
            }
            falseNegatives = List.copyOf(falseNegatives);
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

        Map<TestIdentity, ExecutionState> selectiveStates = mergeStates(selectiveResults, true);
        Map<TestIdentity, ExecutionState> rerunStates = mergeStates(rerunResults, false);
        Map<TestIdentity, TestExecutionResult> fullFailures = new LinkedHashMap<>();
        for (TestExecutionResult result : fullResults) {
            if (result.state() == ExecutionState.FAILED) {
                fullFailures.putIfAbsent(result.identity(), result);
            }
        }

        List<FalseNegative> falseNegatives = new ArrayList<>();
        int confirmedFailures = 0;
        int unreproducedFailures = 0;
        for (TestIdentity identity : fullFailures.keySet()) {
            ExecutionState selectiveState = selectiveStates.get(identity);
            if (selectiveState == ExecutionState.FAILED) {
                confirmedFailures++;
            } else if (selectiveState == ExecutionState.DONE) {
                unreproducedFailures++;
            } else {
                falseNegatives.add(classify(
                        identity, rerunStates.get(identity), recordedCauses.get(identity)));
            }
        }
        falseNegatives.sort(Comparator.comparing(FalseNegative::identity));

        int selectiveOnlyFailures = 0;
        for (Map.Entry<TestIdentity, ExecutionState> entry : selectiveStates.entrySet()) {
            if (entry.getValue() == ExecutionState.FAILED && !fullFailures.containsKey(entry.getKey())) {
                selectiveOnlyFailures++;
            }
        }

        return new Report(
                falseNegatives,
                fullFailures.size(),
                confirmedFailures,
                unreproducedFailures,
                selectiveOnlyFailures);
    }

    private static FalseNegative classify(
            TestIdentity identity,
            ExecutionState rerunState,
            FalseNegativeCategory recordedCause) {
        if (rerunState == ExecutionState.DONE) {
            return new FalseNegative(identity, FalseNegativeCategory.FLAKY, "passed on rerun");
        }
        if (recordedCause != null) {
            return new FalseNegative(identity, recordedCause, "recorded root cause");
        }
        String detail = rerunState == ExecutionState.FAILED
                ? "rerun failed and no root cause recorded"
                : "no root cause recorded";
        return new FalseNegative(identity, FalseNegativeCategory.UNEXPLAINED, detail);
    }

    /**
     * Merges rows per identity. With {@code failureDominates} a FAILED row wins
     * over a DONE row, which wins over SKIPPED; this keeps a failure visible
     * when the same identity was skipped and then retried. For rerun rows the
     * opposite holds: any DONE row marks the test flaky, so a pass wins over a
     * failure.
     */
    private static Map<TestIdentity, ExecutionState> mergeStates(
            List<TestExecutionResult> results, boolean failureDominates) {
        Map<TestIdentity, ExecutionState> states = new LinkedHashMap<>();
        for (TestExecutionResult result : results) {
            ExecutionState previous = states.get(result.identity());
            if (previous == null) {
                states.put(result.identity(), result.state());
            } else if (failureDominates) {
                states.put(result.identity(), higherPriority(previous, result.state()));
            } else {
                states.put(result.identity(), lowerPriority(previous, result.state()));
            }
        }
        return states;
    }

    private static ExecutionState higherPriority(ExecutionState left, ExecutionState right) {
        if (left == ExecutionState.FAILED || right == ExecutionState.FAILED) {
            return ExecutionState.FAILED;
        }
        if (left == ExecutionState.DONE || right == ExecutionState.DONE) {
            return ExecutionState.DONE;
        }
        return ExecutionState.SKIPPED;
    }

    private static ExecutionState lowerPriority(ExecutionState left, ExecutionState right) {
        if (left == ExecutionState.DONE || right == ExecutionState.DONE) {
            return ExecutionState.DONE;
        }
        if (left == ExecutionState.FAILED || right == ExecutionState.FAILED) {
            return ExecutionState.FAILED;
        }
        return ExecutionState.SKIPPED;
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
