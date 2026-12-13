package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 *       {@code FN} is every false negative. Protocol §2 excludes <em>every</em>
 *       failure that passes on rerun, so rerun-passing true positives are
 *       subtracted from both {@code TP} and {@code n}, and the flaky counts are
 *       published next to the bound;</li>
 *   <li>the point estimate is {@code TP / n} (1 when there is no failure to
 *       miss), and the published bound is the exact Clopper-Pearson 95% lower
 *       limit from {@link RecallStatistics};</li>
 *   <li>the decision rule of protocol §1 ({@code boundMet}) is met only with a
 *       lower bound {@code >= 0.99}, zero unexplained and zero
 *       missed-dependency false negatives. Publication additionally requires
 *       the manifest floor and complete rerun evidence
 *       ({@code publicationEligible}).</li>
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
     * <p>Every derived number is validated against its formula, so a
     * deserialized report cannot silently disagree with the count it claims:
     * the point estimate, the Clopper-Pearson lower bound, the rule-of-three
     * approximation and the required failure events are recomputed here.</p>
     *
     * @param failureEvents           independent failure events {@code n = TP + FN},
     *                                flaky failures excluded
     * @param caughtFailureEvents     {@code TP}: non-flaky failures the selective run also failed
     * @param recallPointEstimate     {@code TP / n}, 1 when there is no failure event
     * @param recallLowerBound95      exact Clopper-Pearson 95% lower bound
     * @param ruleOfThreeApproximation optimistic {@code 1 - 3 / n}, never a bound
     * @param flakyExcluded           false negatives excluded as flaky (passed on rerun)
     * @param flakyTruePositives      caught failures excluded as flaky (passed on rerun)
     * @param falseNegatives          false-negative counts per category, all categories
     * @param unexplainedFalseNegatives number of false negatives without a cause
     * @param zeroUnexplainedFalseNegatives true when no false negative is unexplained
     * @param zeroMissedDependencyFalseNegatives true when no graph edge was missed
     * @param requiredFailureEvents   zero-miss events needed for the target bound
     * @param minimumCorpusSizeMet    whether the replayed entries reach the manifest floor
     * @param rerunEvidenceComplete   whether every full-suite failure was rerun
     * @param boundMet                statistical decision rule (protocol §1)
     * @param publicationEligible     {@code boundMet} and the corpus floor and rerun evidence
     * @param publication             {@link #BOUND_MET} or {@link #BOUND_NOT_MET}
     */
    public record RecallSummary(
            int failureEvents,
            int caughtFailureEvents,
            double recallPointEstimate,
            double recallLowerBound95,
            double ruleOfThreeApproximation,
            int flakyExcluded,
            int flakyTruePositives,
            Map<FalseNegativeCategory, Integer> falseNegatives,
            int unexplainedFalseNegatives,
            boolean zeroUnexplainedFalseNegatives,
            boolean zeroMissedDependencyFalseNegatives,
            int requiredFailureEvents,
            boolean minimumCorpusSizeMet,
            boolean rerunEvidenceComplete,
            boolean boundMet,
            boolean publicationEligible,
            String publication) {

        /** Tolerance for recomputed values that round-trip through JSON. */
        private static final double DERIVED_TOLERANCE = 1e-12;

        public RecallSummary {
            if (failureEvents < 0
                    || caughtFailureEvents < 0
                    || flakyExcluded < 0
                    || flakyTruePositives < 0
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
            double expectedPoint = failureEvents == 0
                    ? 1.0
                    : (double) caughtFailureEvents / failureEvents;
            requireDerived(
                    recallPointEstimate, expectedPoint, "recallPointEstimate must equal TP / n");
            requireDerived(
                    recallLowerBound95,
                    RecallStatistics.clopperPearsonLowerBound(
                            caughtFailureEvents, failureEvents),
                    "recallLowerBound95 must equal the Clopper-Pearson lower bound of TP / n");
            requireDerived(
                    ruleOfThreeApproximation,
                    RecallStatistics.ruleOfThreeApproximation(failureEvents),
                    "ruleOfThreeApproximation must equal 1 - 3 / n");
            requireDerived(
                    requiredFailureEvents,
                    RecallStatistics.failureEventsForLowerBound(TARGET_RECALL),
                    "requiredFailureEvents must be the events needed for the target bound");
            boolean met = recallLowerBound95 >= TARGET_RECALL
                    && zeroUnexplainedFalseNegatives
                    && zeroMissedDependencyFalseNegatives;
            if (boundMet != met) {
                throw new IllegalArgumentException(
                        "boundMet must follow from the bound and the two zero rules");
            }
            boolean eligible = boundMet && minimumCorpusSizeMet && rerunEvidenceComplete;
            if (publicationEligible != eligible) {
                throw new IllegalArgumentException(
                        "publicationEligible must follow from boundMet, the corpus floor "
                                + "and rerun evidence");
            }
            if (!BOUND_MET.equals(publication) && !BOUND_NOT_MET.equals(publication)) {
                throw new IllegalArgumentException(
                        "publication must be '" + BOUND_MET + "' or '" + BOUND_NOT_MET + "'");
            }
            if (publicationEligible != BOUND_MET.equals(publication)) {
                throw new IllegalArgumentException("publication must match publicationEligible");
            }
            Map<FalseNegativeCategory, Integer> ordered = new LinkedHashMap<>();
            for (FalseNegativeCategory category : FalseNegativeCategory.values()) {
                ordered.put(category, falseNegatives.get(category));
            }
            falseNegatives = Collections.unmodifiableMap(ordered);
        }

        private static void requireDerived(double actual, double expected, String message) {
            if (!Double.isFinite(actual) || Math.abs(actual - expected) > DERIVED_TOLERANCE) {
                throw new IllegalArgumentException(
                        message + " (expected " + expected + ", got " + actual + ")");
            }
        }
    }

    /**
     * Deterministic corpus validation report.
     *
     * <p>The recall block is serialized flat next to the corpus fields, in the
     * shape of protocol §7. {@code corpusManifestSha256} is the SHA-256 of the
     * <em>canonical</em> manifest document ({@link CorpusManifest#toJson()}),
     * not of the manifest file bytes: the hash is formatting-independent so
     * anybody can recompute it from the parsed manifest, while a file hash
     * would change with whitespace. The CLI summary prints the file hash too
     * when a manifest file was read, so the two can be cross-checked.</p>
     *
     * <p>The per-replay {@link MetricsReport} block of protocol §6 is not
     * assembled here: the CLI has no {@code totalTests} universe input (the
     * protocol requires it to be passed explicitly, never inferred), and
     * protocol §7 itself marks that integration as future work. This report
     * carries the pre-registered validation block and the per-entry comparison
     * evidence instead.</p>
     *
     * @param corpusManifestSha256 canonical manifest hash, or {@link #NO_MANIFEST}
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
            if (!NO_MANIFEST.equals(corpusManifestSha256)
                    && !corpusManifestSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException(
                        "corpusManifestSha256 must be '" + NO_MANIFEST
                                + "' or 64 lowercase hex characters");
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

        /**
         * Serializes this report to compact JSON, with the recall block flat
         * next to the corpus fields (protocol §7).
         */
        public String toJson() {
            try {
                ObjectNode root = JSON.valueToTree(this);
                ObjectNode recall = (ObjectNode) root.remove("recall");
                ObjectNode flat = JSON.createObjectNode();
                flat.set("corpusManifestSha256", root.get("corpusManifestSha256"));
                flat.set("replays", root.get("replays"));
                recall.fields().forEachRemaining(
                        field -> flat.set(field.getKey(), field.getValue()));
                flat.set("entries", root.get("entries"));
                return JSON.writeValueAsString(flat);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize CorpusReport", e);
            }
        }

        /**
         * Deserializes and validates a report. Both the flat protocol shape
         * and the nested Java shape are accepted; every recall field is
         * revalidated against its formula.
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
                JsonNode parsed = JSON.readTree(json);
                if (!(parsed instanceof ObjectNode root)) {
                    throw new IllegalArgumentException("CorpusReport JSON must be an object");
                }
                if (!root.has("recall")) {
                    ObjectNode recall = JSON.createObjectNode();
                    List<String> names = new ArrayList<>();
                    root.fieldNames().forEachRemaining(names::add);
                    for (String name : names) {
                        if (!name.equals("corpusManifestSha256")
                                && !name.equals("replays")
                                && !name.equals("entries")) {
                            recall.set(name, root.remove(name));
                        }
                    }
                    root.set("recall", recall);
                }
                CorpusReport report = JSON.treeToValue(root, CorpusReport.class);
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
        return aggregateEntries(manifest, orderedEntries(manifest, entries, true));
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
        return aggregateEntries(manifest, orderedEntries(manifest, entries, false));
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

    private CorpusReport aggregateEntries(CorpusManifest manifest, List<ReplayEntry> ordered) {
        List<EntryOutcome> outcomes = new ArrayList<>();
        for (ReplayEntry entry : ordered) {
            outcomes.add(compare(entry));
        }
        return report(sha256Hex(manifest.toJson()), outcomes,
                ordered.size() >= manifest.minimumCorpusSize());
    }

    /**
     * Aggregates previously published reports without a registered corpus: the
     * manifest hash is the {@link #NO_MANIFEST} sentinel and the minimum corpus
     * size is never met.
     *
     * <p>Entries are the source of truth: the recall block is recomputed from
     * them instead of being copied from the inputs, so an aggregate cannot
     * inherit a stale bound. A commit replayed twice is rejected.</p>
     *
     * @param reports published per-entry corpus reports
     * @return the aggregated corpus report
     * @throws IllegalArgumentException when the list is null or empty, a report
     *                                  is null, or a commit is repeated
     */
    public CorpusReport aggregate(List<CorpusReport> reports) {
        return report(NO_MANIFEST, mergeOutcomes(reports), false);
    }

    /**
     * Aggregates previously published reports under a manifest: the manifest
     * hash is recomputed and the floor applies to the aggregated replays.
     *
     * @param manifest the pre-registered corpus manifest
     * @param reports  published per-entry corpus reports, a subset of the manifest
     * @return the aggregated corpus report, in manifest order
     * @throws IllegalArgumentException when an argument is null, a commit is
     *                                  repeated or an entry is not in the manifest
     */
    public CorpusReport aggregate(CorpusManifest manifest, List<CorpusReport> reports) {
        if (manifest == null) {
            throw new IllegalArgumentException("manifest must not be null");
        }
        Map<String, EntryOutcome> byCommit = new LinkedHashMap<>();
        for (EntryOutcome outcome : mergeOutcomes(reports)) {
            byCommit.put(outcome.corpusEntry().commit(), outcome);
        }
        List<EntryOutcome> ordered = new ArrayList<>();
        for (CorpusManifest.CorpusEntry manifestEntry : manifest.entries()) {
            EntryOutcome outcome = byCommit.remove(manifestEntry.commit());
            if (outcome != null) {
                ordered.add(outcome);
            }
        }
        if (!byCommit.isEmpty()) {
            throw new IllegalArgumentException(
                    "replay commit is not in the corpus manifest: "
                            + byCommit.keySet().iterator().next());
        }
        return report(sha256Hex(manifest.toJson()), ordered,
                ordered.size() >= manifest.minimumCorpusSize());
    }

    private static List<EntryOutcome> mergeOutcomes(List<CorpusReport> reports) {
        if (reports == null || reports.isEmpty()) {
            throw new IllegalArgumentException("reports must not be null or empty");
        }
        Map<String, EntryOutcome> byCommit = new LinkedHashMap<>();
        for (CorpusReport report : reports) {
            if (report == null) {
                throw new IllegalArgumentException("reports must not contain null elements");
            }
            for (EntryOutcome outcome : report.entries()) {
                String commit = outcome.corpusEntry().commit();
                if (byCommit.putIfAbsent(commit, outcome) != null) {
                    throw new IllegalArgumentException("duplicate replay for commit " + commit);
                }
            }
        }
        return new ArrayList<>(byCommit.values());
    }

    private static CorpusReport report(
            String manifestHash, List<EntryOutcome> outcomes, boolean minimumCorpusSizeMet) {
        int caught = 0;
        int flakyTruePositives = 0;
        int rerunCovered = 0;
        int fullFailures = 0;
        Map<FalseNegativeCategory, Integer> counts = new EnumMap<>(FalseNegativeCategory.class);
        for (FalseNegativeCategory category : FalseNegativeCategory.values()) {
            counts.put(category, 0);
        }
        for (EntryOutcome outcome : outcomes) {
            ShadowComparison.Report comparison = outcome.comparison();
            caught += comparison.recallConfirmedFailures();
            flakyTruePositives += comparison.flakyConfirmedFailures();
            rerunCovered += comparison.rerunCoveredFailures();
            fullFailures += comparison.fullSuiteFailures();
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
        boolean rerunEvidenceComplete = rerunCovered == fullFailures;
        boolean publicationEligible =
                boundMet && minimumCorpusSizeMet && rerunEvidenceComplete;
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
                flakyTruePositives,
                orderedCounts,
                counts.get(FalseNegativeCategory.UNEXPLAINED),
                zeroUnexplained,
                zeroMissed,
                RecallStatistics.failureEventsForLowerBound(TARGET_RECALL),
                minimumCorpusSizeMet,
                rerunEvidenceComplete,
                boundMet,
                publicationEligible,
                publicationEligible ? BOUND_MET : BOUND_NOT_MET);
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
