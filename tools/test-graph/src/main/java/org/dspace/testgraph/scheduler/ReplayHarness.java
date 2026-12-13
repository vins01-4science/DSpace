package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.dspace.testgraph.scheduler.ShadowComparison.FalseNegativeCategory;

/**
 * Pure replay harness for M5 shadow validation.
 *
 * <p>Given the pre-registered {@link CorpusManifest} and, for each replayed
 * entry, the selective results, the full-suite reference results, the rerun
 * evidence and the recorded root causes, the harness runs
 * {@link ShadowComparison} per entry and aggregates the corpus-level recall
 * described by {@code docs/VALIDATION-PROTOCOL.md}:</p>
 *
 * <ul>
 *   <li>{@code n = TP + FN} counted in <em>failure events</em>, not commits:
 *       {@code TP} is a full-suite failure the selective run also failed, and
 *       {@code FN} is every false negative except the flaky ones (the protocol
 *       excludes failures that pass on rerun from recall);</li>
 *   <li>the point estimate is {@code TP / n} (1 when there is no failure to
 *       miss), and the published bound is the exact Clopper-Pearson 95% lower
 *       limit from {@link RecallStatistics};</li>
 *   <li>the decision rule of protocol §1 is met only with a lower bound
 *       {@code >= 0.99}, zero unexplained and zero missed-dependency false
 *       negatives.</li>
 * </ul>
 *
 * <p><strong>Manifest coverage.</strong> {@link #replay(CorpusManifest, List)}
 * requires every manifest entry exactly once: a missing or extra replay is a
 * corpus bookkeeping bug and is rejected instead of silently changing the
 * bound. {@link #replayPartial(CorpusManifest, List)} accepts a subset for
 * incremental CI shadow runs, and {@link #replayWithoutManifest(List)} serves a
 * live PR replay with no registered corpus (the manifest hash is then the
 * {@link #NO_MANIFEST} sentinel and the minimum corpus size is never met).</p>
 *
 * <p>The manifest hash is the SHA-256 of the canonical {@link
 * CorpusManifest#toJson()} document, so it is stable under file formatting and
 * recomputable from the manifest content. The harness is pure and
 * deterministic: it performs no IO and the same inputs always produce the same
 * report.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ReplayHarness {

    /** Recall target of the pre-registered protocol. */
    public static final double TARGET_RECALL = 0.99;

    /** Manifest hash used when a replay has no registered corpus. */
    public static final String NO_MANIFEST = "none";

    /** Publication verdict when the decision rule is met. */
    public static final String BOUND_MET = "bound met";

    /** Publication verdict when the decision rule is not met. */
    public static final String BOUND_NOT_MET = "bound not met";

    private static final double RATE_TOLERANCE = 1e-9;

    private static final ObjectMapper JSON = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /**
     * One replayed corpus entry with the evidence needed to compare it.
     *
     * @param corpusEntry      the manifest entry this replay belongs to
     * @param selectiveResults results of the selective run
     * @param fullResults      results of the full-suite reference run (ground truth)
     * @param rerunResults     reruns of failures, used to detect flakiness
     * @param recordedCauses   manually recorded root causes, may omit tests
     */
    public record ReplayEntry(
            CorpusManifest.CorpusEntry corpusEntry,
            List<TestExecutionResult> selectiveResults,
            List<TestExecutionResult> fullResults,
            List<TestExecutionResult> rerunResults,
            Map<TestIdentity, FalseNegativeCategory> recordedCauses) {

        public ReplayEntry {
            if (corpusEntry == null) {
                throw new IllegalArgumentException("corpusEntry must not be null");
            }
            selectiveResults = copyResults(selectiveResults, "selectiveResults");
            fullResults = copyResults(fullResults, "fullResults");
            rerunResults = copyResults(rerunResults, "rerunResults");
            if (recordedCauses == null) {
                throw new IllegalArgumentException("recordedCauses must not be null");
            }
            recordedCauses.forEach((identity, category) -> {
                if (identity == null || category == null) {
                    throw new IllegalArgumentException(
                            "recordedCauses must not contain null keys or values");
                }
            });
            recordedCauses = Collections.unmodifiableMap(new LinkedHashMap<>(recordedCauses));
        }

        /** A replay without rerun evidence or recorded causes. */
        public ReplayEntry(
                CorpusManifest.CorpusEntry corpusEntry,
                List<TestExecutionResult> selectiveResults,
                List<TestExecutionResult> fullResults) {
            this(corpusEntry, selectiveResults, fullResults, List.of(), Map.of());
        }

        /** A replay with rerun evidence but without recorded causes. */
        public ReplayEntry(
                CorpusManifest.CorpusEntry corpusEntry,
                List<TestExecutionResult> selectiveResults,
                List<TestExecutionResult> fullResults,
                List<TestExecutionResult> rerunResults) {
            this(corpusEntry, selectiveResults, fullResults, rerunResults, Map.of());
        }
    }

    /**
     * Outcome of one replayed entry.
     *
     * @param corpusEntry the manifest entry
     * @param comparison  the shadow comparison against the full reference
     */
    public record EntryOutcome(
            CorpusManifest.CorpusEntry corpusEntry, ShadowComparison.Report comparison) {

        public EntryOutcome {
            if (corpusEntry == null || comparison == null) {
                throw new IllegalArgumentException(
                        "corpusEntry and comparison must not be null");
            }
        }

        /** Number of false negatives of the given category in this entry. */
        public long count(FalseNegativeCategory category) {
            return comparison.count(category);
        }
    }

    /**
     * Published recall block of a corpus report (protocol §7).
     *
     * @param failureEvents           independent failure events {@code n = TP + FN}
     * @param caughtFailureEvents     {@code TP}: failures the selective run also failed
     * @param recallPointEstimate     {@code TP / n}, 1 when there is no failure event
     * @param recallLowerBound95      exact Clopper-Pearson 95% lower bound
     * @param ruleOfThreeApproximation optimistic {@code 1 - 3 / n}, never a bound
     * @param flakyExcluded           false negatives excluded as flaky (passed on rerun)
     * @param falseNegatives          false-negative counts per category, all categories
     * @param unexplainedFalseNegatives number of false negatives without a cause
     * @param zeroUnexplainedFalseNegatives true when no false negative is unexplained
     * @param zeroMissedDependencyFalseNegatives true when no graph edge was missed
     * @param requiredFailureEvents   zero-miss events needed for the target bound
     * @param minimumCorpusSizeMet    whether the replayed entries reach the manifest floor
     * @param boundMet                whether the protocol decision rule is met
     * @param publication             {@link #BOUND_MET} or {@link #BOUND_NOT_MET}
     */
    public record RecallSummary(
            int failureEvents,
            int caughtFailureEvents,
            double recallPointEstimate,
            double recallLowerBound95,
            double ruleOfThreeApproximation,
            int flakyExcluded,
            Map<FalseNegativeCategory, Integer> falseNegatives,
            int unexplainedFalseNegatives,
            boolean zeroUnexplainedFalseNegatives,
            boolean zeroMissedDependencyFalseNegatives,
            int requiredFailureEvents,
            boolean minimumCorpusSizeMet,
            boolean boundMet,
            String publication) {

        public RecallSummary {
            if (failureEvents < 0
                    || caughtFailureEvents < 0
                    || flakyExcluded < 0
                    || unexplainedFalseNegatives < 0
                    || requiredFailureEvents < 0) {
                throw new IllegalArgumentException("counts must be >= 0");
            }
            if (caughtFailureEvents > failureEvents) {
                throw new IllegalArgumentException(
                        "caughtFailureEvents must not exceed failureEvents");
            }
            requireRate(recallPointEstimate, "recallPointEstimate");
            requireRate(recallLowerBound95, "recallLowerBound95");
            requireRate(ruleOfThreeApproximation, "ruleOfThreeApproximation");
            if (recallLowerBound95 > recallPointEstimate + RATE_TOLERANCE) {
                throw new IllegalArgumentException(
                        "recallLowerBound95 must not exceed recallPointEstimate");
            }
            if (falseNegatives == null) {
                throw new IllegalArgumentException("falseNegatives must not be null");
            }
            if (falseNegatives.size() != FalseNegativeCategory.values().length) {
                throw new IllegalArgumentException(
                        "falseNegatives must carry exactly one count per category");
            }
            int total = 0;
            for (FalseNegativeCategory category : FalseNegativeCategory.values()) {
                Integer count = falseNegatives.get(category);
                if (count == null || count < 0) {
                    throw new IllegalArgumentException(
                            "falseNegatives needs a non-negative count for " + category);
                }
                total += count;
            }
            if (flakyExcluded != falseNegatives.get(FalseNegativeCategory.FLAKY)) {
                throw new IllegalArgumentException(
                        "flakyExcluded must equal the FLAKY false-negative count");
            }
            if (unexplainedFalseNegatives
                    != falseNegatives.get(FalseNegativeCategory.UNEXPLAINED)) {
                throw new IllegalArgumentException(
                        "unexplainedFalseNegatives must equal the UNEXPLAINED count");
            }
            if (zeroUnexplainedFalseNegatives != (unexplainedFalseNegatives == 0)) {
                throw new IllegalArgumentException(
                        "zeroUnexplainedFalseNegatives must match the UNEXPLAINED count");
            }
            if (zeroMissedDependencyFalseNegatives
                    != (falseNegatives.get(FalseNegativeCategory.MISSED_DEPENDENCY) == 0)) {
                throw new IllegalArgumentException(
                        "zeroMissedDependencyFalseNegatives must match the "
                                + "MISSED_DEPENDENCY count");
            }
            if (failureEvents != caughtFailureEvents + total - flakyExcluded) {
                throw new IllegalArgumentException(
                        "failureEvents must equal caught + non-flaky false negatives");
            }
            boolean met = recallLowerBound95 >= TARGET_RECALL
                    && zeroUnexplainedFalseNegatives
                    && zeroMissedDependencyFalseNegatives;
            if (boundMet != met) {
                throw new IllegalArgumentException(
                        "boundMet must follow from the bound and the two zero rules");
            }
            if (!BOUND_MET.equals(publication) && !BOUND_NOT_MET.equals(publication)) {
                throw new IllegalArgumentException(
                        "publication must be '" + BOUND_MET + "' or '" + BOUND_NOT_MET + "'");
            }
            if (boundMet != BOUND_MET.equals(publication)) {
                throw new IllegalArgumentException("publication must match boundMet");
            }
            Map<FalseNegativeCategory, Integer> ordered = new LinkedHashMap<>();
            for (FalseNegativeCategory category : FalseNegativeCategory.values()) {
                ordered.put(category, falseNegatives.get(category));
            }
            falseNegatives = Collections.unmodifiableMap(ordered);
        }
    }

    /**
     * Deterministic corpus validation report.
     *
     * @param corpusManifestSha256 SHA-256 of the canonical manifest, or {@link #NO_MANIFEST}
     * @param replays              number of replayed entries aggregated here
     * @param recall               the published recall block
     * @param entries              per-entry outcomes, in manifest order
     */
    public record CorpusReport(
            String corpusManifestSha256,
            int replays,
            RecallSummary recall,
            List<EntryOutcome> entries) {

        public CorpusReport {
            if (corpusManifestSha256 == null || corpusManifestSha256.isBlank()) {
                throw new IllegalArgumentException("corpusManifestSha256 must not be blank");
            }
            if (recall == null) {
                throw new IllegalArgumentException("recall must not be null");
            }
            if (entries == null) {
                throw new IllegalArgumentException("entries must not be null");
            }
            for (EntryOutcome entry : entries) {
                if (entry == null) {
                    throw new IllegalArgumentException("entries must not contain null elements");
                }
            }
            entries = List.copyOf(entries);
            if (replays != entries.size()) {
                throw new IllegalArgumentException(
                        "replays must equal the number of entry outcomes");
            }
        }

        /** Serializes this report to compact JSON. */
        public String toJson() {
            try {
                return JSON.writeValueAsString(this);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize CorpusReport", e);
            }
        }

        /**
         * Deserializes and validates a report.
         *
         * @param json the JSON document
         * @return the validated report
         * @throws IllegalArgumentException when the JSON is blank, malformed or
         *                                  inconsistent
         */
        public static CorpusReport fromJson(String json) {
            if (json == null || json.isBlank()) {
                throw new IllegalArgumentException("CorpusReport JSON must not be blank");
            }
            try {
                CorpusReport report = JSON.readValue(json, CorpusReport.class);
                if (report == null) {
                    throw new IllegalArgumentException("CorpusReport JSON must not be null");
                }
                return report;
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid CorpusReport JSON", e);
            }
        }
    }

    /** Compares one replayed entry against its full-suite reference. */
    public EntryOutcome compare(ReplayEntry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("entry must not be null");
        }
        return new EntryOutcome(
                entry.corpusEntry(),
                ShadowComparison.compare(
                        entry.selectiveResults(),
                        entry.fullResults(),
                        entry.rerunResults(),
                        entry.recordedCauses()));
    }

    /**
     * Replays a complete corpus: every manifest entry must be present exactly
     * once, and every replay must belong to the manifest.
     *
     * @param manifest the pre-registered corpus manifest
     * @param entries  one replay per manifest entry, in any order
     * @return the corpus validation report, in manifest order
     * @throws IllegalArgumentException when an argument is null or the entries
     *                                  do not cover the manifest exactly
     */
    public CorpusReport replay(CorpusManifest manifest, List<ReplayEntry> entries) {
        return aggregate(manifest, orderedEntries(manifest, entries, true));
    }

    /**
     * Replays a subset of a manifest, for incremental CI shadow runs.
     *
     * @param manifest the pre-registered corpus manifest
     * @param entries  a subset of the manifest entries, at most one per commit
     * @return the corpus validation report of the supplied entries
     * @throws IllegalArgumentException when an argument is null, an entry is
     *                                  not in the manifest or is repeated
     */
    public CorpusReport replayPartial(CorpusManifest manifest, List<ReplayEntry> entries) {
        return aggregate(manifest, orderedEntries(manifest, entries, false));
    }

    /**
     * Replays entries without a registered corpus: the manifest hash is the
     * {@link #NO_MANIFEST} sentinel and the minimum corpus size is never met.
     *
     * @param entries the replays, at most one per commit
     * @return the corpus validation report
     * @throws IllegalArgumentException when the list is null or a commit is repeated
     */
    public CorpusReport replayWithoutManifest(List<ReplayEntry> entries) {
        requireEntries(entries);
        Map<String, ReplayEntry> unique = uniqueByCommit(entries);
        List<EntryOutcome> outcomes = new ArrayList<>();
        for (ReplayEntry entry : unique.values()) {
            outcomes.add(compare(entry));
        }
        return report(NO_MANIFEST, outcomes, false);
    }

    private static List<ReplayEntry> orderedEntries(
            CorpusManifest manifest, List<ReplayEntry> entries, boolean requireFullCoverage) {
        if (manifest == null) {
            throw new IllegalArgumentException("manifest must not be null");
        }
        requireEntries(entries);
        Map<String, ReplayEntry> byCommit = uniqueByCommit(entries);
        List<ReplayEntry> ordered = new ArrayList<>();
        for (CorpusManifest.CorpusEntry manifestEntry : manifest.entries()) {
            ReplayEntry entry = byCommit.remove(manifestEntry.commit());
            if (entry == null) {
                if (requireFullCoverage) {
                    throw new IllegalArgumentException(
                            "missing replay for commit " + manifestEntry.commit());
                }
            } else {
                ordered.add(entry);
            }
        }
        if (!byCommit.isEmpty()) {
            throw new IllegalArgumentException(
                    "replay commit is not in the corpus manifest: "
                            + byCommit.keySet().iterator().next());
        }
        return ordered;
    }

    private static Map<String, ReplayEntry> uniqueByCommit(List<ReplayEntry> entries) {
        Map<String, ReplayEntry> byCommit = new LinkedHashMap<>();
        for (ReplayEntry entry : entries) {
            String commit = entry.corpusEntry().commit();
            if (byCommit.putIfAbsent(commit, entry) != null) {
                throw new IllegalArgumentException("duplicate replay for commit " + commit);
            }
        }
        return byCommit;
    }

    private static void requireEntries(List<ReplayEntry> entries) {
        if (entries == null) {
            throw new IllegalArgumentException("entries must not be null");
        }
        for (ReplayEntry entry : entries) {
            if (entry == null) {
                throw new IllegalArgumentException("entries must not contain null elements");
            }
        }
    }

    private CorpusReport aggregate(CorpusManifest manifest, List<ReplayEntry> ordered) {
        List<EntryOutcome> outcomes = new ArrayList<>();
        for (ReplayEntry entry : ordered) {
            outcomes.add(compare(entry));
        }
        return report(sha256Hex(manifest.toJson()), outcomes,
                ordered.size() >= manifest.minimumCorpusSize());
    }

    private static CorpusReport report(
            String manifestHash, List<EntryOutcome> outcomes, boolean minimumCorpusSizeMet) {
        int caught = 0;
        Map<FalseNegativeCategory, Integer> counts = new EnumMap<>(FalseNegativeCategory.class);
        for (FalseNegativeCategory category : FalseNegativeCategory.values()) {
            counts.put(category, 0);
        }
        for (EntryOutcome outcome : outcomes) {
            caught += outcome.comparison().confirmedFailures();
            for (FalseNegativeCategory category : FalseNegativeCategory.values()) {
                counts.merge(category, (int) outcome.count(category), Integer::sum);
            }
        }
        int flaky = counts.get(FalseNegativeCategory.FLAKY);
        int total = counts.values().stream().mapToInt(Integer::intValue).sum();
        int failureEvents = caught + total - flaky;
        double pointEstimate = failureEvents == 0 ? 1.0 : (double) caught / failureEvents;
        double lowerBound = RecallStatistics.clopperPearsonLowerBound(caught, failureEvents);
        boolean zeroUnexplained = counts.get(FalseNegativeCategory.UNEXPLAINED) == 0;
        boolean zeroMissed = counts.get(FalseNegativeCategory.MISSED_DEPENDENCY) == 0;
        boolean boundMet = lowerBound >= TARGET_RECALL && zeroUnexplained && zeroMissed;
        Map<FalseNegativeCategory, Integer> orderedCounts = new LinkedHashMap<>();
        for (FalseNegativeCategory category : FalseNegativeCategory.values()) {
            orderedCounts.put(category, counts.get(category));
        }
        RecallSummary summary = new RecallSummary(
                failureEvents,
                caught,
                pointEstimate,
                lowerBound,
                RecallStatistics.ruleOfThreeApproximation(failureEvents),
                flaky,
                orderedCounts,
                counts.get(FalseNegativeCategory.UNEXPLAINED),
                zeroUnexplained,
                zeroMissed,
                RecallStatistics.failureEventsForLowerBound(TARGET_RECALL),
                minimumCorpusSizeMet,
                boundMet,
                boundMet ? BOUND_MET : BOUND_NOT_MET);
        return new CorpusReport(manifestHash, outcomes.size(), summary, outcomes);
    }

    private static List<TestExecutionResult> copyResults(
            List<TestExecutionResult> results, String name) {
        if (results == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
        for (TestExecutionResult result : results) {
            if (result == null) {
                throw new IllegalArgumentException(name + " must not contain null elements");
            }
        }
        return List.copyOf(results);
    }

    private static void requireRate(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0 || value > 1.0) {
            throw new IllegalArgumentException(name + " must be in [0, 1]");
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
