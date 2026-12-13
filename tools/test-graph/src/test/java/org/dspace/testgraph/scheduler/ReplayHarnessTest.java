package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ReplayHarness}: per-entry shadow comparison, corpus recall
 * aggregation, Clopper-Pearson publication and manifest coverage rules.
 */
class ReplayHarnessTest {

    private static final String WINDOW_FROM = "2025-01-01T00:00:00Z";
    private static final String WINDOW_TO = "2025-12-31T23:59:59Z";
    private static final String MERGED_AT = "2025-06-01T12:00:00Z";

    private final ReplayHarness harness = new ReplayHarness();

    private static TestIdentity id(String testClass) {
        return new TestIdentity("dspace-api", testClass);
    }

    private static TestExecutionResult failed(String testClass) {
        return TestExecutionResult.failed(id(testClass), 1, 10, "boom");
    }

    private static TestExecutionResult passed(String testClass) {
        return TestExecutionResult.done(id(testClass), 10);
    }

    private static TestExecutionResult skipped(String testClass) {
        return TestExecutionResult.skipped(id(testClass), 0);
    }

    private static CorpusManifest.CorpusEntry entry(String commit) {
        return new CorpusManifest.CorpusEntry(commit, 42, MERGED_AT);
    }

    private static CorpusManifest manifest(CorpusManifest.CorpusEntry... entries) {
        return new CorpusManifest(
                CorpusManifest.SCHEMA_VERSION,
                List.of(entries),
                "systematic every k-th merged PR",
                new CorpusManifest.Window(WINDOW_FROM, WINDOW_TO),
                300,
                "replay corpus");
    }

    private static ReplayHarness.ReplayEntry replay(
            String commit,
            List<TestExecutionResult> selective,
            List<TestExecutionResult> full) {
        return new ReplayHarness.ReplayEntry(entry(commit), selective, full);
    }

    @Test
    void singleEntryWithoutFalseNegativesPublishesItsBound() {
        ReplayHarness.CorpusReport report = harness.replay(
                manifest(entry("a")),
                List.of(replay("a", List.of(failed("A")), List.of(failed("A")))));

        assertEquals(1, report.replays());
        assertEquals(1, report.entries().size());
        assertEquals("a", report.entries().get(0).corpusEntry().commit());
        assertEquals(1, report.recall().failureEvents());
        assertEquals(1, report.recall().caughtFailureEvents());
        assertEquals(1.0, report.recall().recallPointEstimate());
        assertEquals(
                RecallStatistics.clopperPearsonLowerBound(1, 1),
                report.recall().recallLowerBound95());
        assertEquals(RecallStatistics.ruleOfThreeApproximation(1),
                report.recall().ruleOfThreeApproximation());
        assertTrue(report.recall().zeroUnexplainedFalseNegatives());
        assertTrue(report.recall().zeroMissedDependencyFalseNegatives());
        // One failure event is nowhere near the 368 the protocol requires.
        assertFalse(report.recall().boundMet());
        assertEquals(ReplayHarness.BOUND_NOT_MET, report.recall().publication());
        assertEquals(
                RecallStatistics.failureEventsForLowerBound(ReplayHarness.TARGET_RECALL),
                report.recall().requiredFailureEvents());
        assertFalse(report.recall().minimumCorpusSizeMet());
    }

    @Test
    void unexplainedFalseNegativeLowersRecallToZero() {
        ReplayHarness.CorpusReport report = harness.replay(
                manifest(entry("a")),
                List.of(replay("a", List.of(skipped("A")), List.of(failed("A")))));

        assertEquals(0, report.recall().caughtFailureEvents());
        assertEquals(1, report.recall().failureEvents());
        assertEquals(0.0, report.recall().recallPointEstimate());
        assertEquals(0.0, report.recall().recallLowerBound95());
        assertEquals(
                1, report.recall().falseNegatives()
                        .get(ShadowComparison.FalseNegativeCategory.UNEXPLAINED));
        assertEquals(1, report.recall().unexplainedFalseNegatives());
        assertFalse(report.recall().zeroUnexplainedFalseNegatives());
        assertFalse(report.recall().boundMet());
    }

    @Test
    void flakyFalseNegativesAreExcludedFromRecall() {
        ReplayHarness.ReplayEntry replay = new ReplayHarness.ReplayEntry(
                entry("a"),
                List.of(failed("A")),
                List.of(failed("A"), failed("B")),
                List.of(passed("B")));

        ReplayHarness.CorpusReport report = harness.replay(manifest(entry("a")), List.of(replay));

        assertEquals(1, report.recall().failureEvents());
        assertEquals(1, report.recall().caughtFailureEvents());
        assertEquals(1, report.recall().flakyExcluded());
        assertEquals(
                1, report.recall().falseNegatives()
                        .get(ShadowComparison.FalseNegativeCategory.FLAKY));
        assertEquals(0, report.recall().unexplainedFalseNegatives());
        assertEquals(1.0, report.recall().recallPointEstimate());
    }

    @Test
    void missedDependencyIsPublishedEvenWhenNothingIsUnexplained() {
        ReplayHarness.ReplayEntry replay = new ReplayHarness.ReplayEntry(
                entry("a"),
                List.of(),
                List.of(failed("A")),
                List.of(failed("A")),
                Map.of(id("A"), ShadowComparison.FalseNegativeCategory.MISSED_DEPENDENCY));

        ReplayHarness.CorpusReport report = harness.replay(manifest(entry("a")), List.of(replay));

        assertTrue(report.recall().zeroUnexplainedFalseNegatives());
        assertFalse(report.recall().zeroMissedDependencyFalseNegatives());
        assertEquals(
                1, report.recall().falseNegatives()
                        .get(ShadowComparison.FalseNegativeCategory.MISSED_DEPENDENCY));
        assertFalse(report.recall().boundMet());
    }

    @Test
    void boundIsMetExactlyAtThePreRegisteredThreshold() {
        List<ReplayHarness.ReplayEntry> entries = new ArrayList<>();
        for (int i = 0; i < 368; i++) {
            entries.add(replay(
                    "c" + i, List.of(failed("T" + i)), List.of(failed("T" + i))));
        }

        ReplayHarness.CorpusReport met = harness.replayWithoutManifest(entries);
        assertEquals(368, met.recall().failureEvents());
        assertEquals(368, met.recall().caughtFailureEvents());
        assertTrue(met.recall().boundMet());
        // No manifest: the corpus floor is never met, so nothing is published.
        assertFalse(met.recall().minimumCorpusSizeMet());
        assertFalse(met.recall().publicationEligible());
        assertEquals(ReplayHarness.BOUND_NOT_MET, met.recall().publication());

        ReplayHarness.CorpusReport notMet = harness.replayWithoutManifest(
                entries.subList(0, 367));
        assertEquals(367, notMet.recall().failureEvents());
        assertFalse(notMet.recall().boundMet());

        CorpusManifest.CorpusEntry[] manifestEntries = new CorpusManifest.CorpusEntry[368];
        List<ReplayHarness.ReplayEntry> rerunEntries = new ArrayList<>();
        for (int i = 0; i < 368; i++) {
            manifestEntries[i] = entry("c" + i);
            rerunEntries.add(new ReplayHarness.ReplayEntry(
                    entry("c" + i),
                    List.of(failed("T" + i)),
                    List.of(failed("T" + i)),
                    List.of(failed("T" + i))));
        }
        // Same numbers without rerun evidence: the bound is met but the flaky
        // exclusion is unbacked, so publication stays blocked.
        ReplayHarness.CorpusReport noRerun =
                harness.replay(manifest(manifestEntries), entries);
        assertTrue(noRerun.recall().boundMet());
        assertTrue(noRerun.recall().minimumCorpusSizeMet());
        assertFalse(noRerun.recall().rerunEvidenceComplete());
        assertFalse(noRerun.recall().publicationEligible());
        assertEquals(ReplayHarness.BOUND_NOT_MET, noRerun.recall().publication());

        ReplayHarness.CorpusReport published =
                harness.replay(manifest(manifestEntries), rerunEntries);
        assertTrue(published.recall().boundMet());
        assertTrue(published.recall().minimumCorpusSizeMet());
        assertTrue(published.recall().rerunEvidenceComplete());
        assertTrue(published.recall().publicationEligible());
        assertEquals(ReplayHarness.BOUND_MET, published.recall().publication());
    }

    @Test
    void flakyTruePositivesAreExcludedFromRecall() {
        List<ReplayHarness.ReplayEntry> entries = new ArrayList<>();
        for (int i = 0; i < 367; i++) {
            entries.add(replay(
                    "c" + i, List.of(failed("T" + i)), List.of(failed("T" + i))));
        }
        entries.add(new ReplayHarness.ReplayEntry(
                entry("flaky"),
                List.of(failed("TF")),
                List.of(failed("TF")),
                List.of(passed("TF"))));

        ReplayHarness.CorpusReport report = harness.replayWithoutManifest(entries);

        // Protocol §2 excludes the rerun-passing caught failure: 367 events,
        // not 368, so the 99% bound is no longer met.
        assertEquals(367, report.recall().failureEvents());
        assertEquals(367, report.recall().caughtFailureEvents());
        assertEquals(1, report.recall().flakyTruePositives());
        assertEquals(
                RecallStatistics.clopperPearsonLowerBound(367, 367),
                report.recall().recallLowerBound95());
        assertTrue(RecallStatistics.clopperPearsonLowerBound(368, 368)
                >= ReplayHarness.TARGET_RECALL);
        assertFalse(report.recall().boundMet());
    }

    @Test
    void deserializationRejectsATamperedReport() throws Exception {
        ReplayHarness.CorpusReport report = harness.replayWithoutManifest(
                List.of(replay("a", List.of(failed("A")), List.of(failed("A")))));
        String json = report.toJson();

        assertThrows(
                IllegalArgumentException.class,
                () -> ReplayHarness.CorpusReport.fromJson(
                        tamper(json, "recallLowerBound95", 0.995)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ReplayHarness.CorpusReport.fromJson(
                        tamper(json, "recallPointEstimate", 0.5)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ReplayHarness.CorpusReport.fromJson(
                        tamper(json, "ruleOfThreeApproximation", 0.5)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ReplayHarness.CorpusReport.fromJson(
                        tamper(json, "requiredFailureEvents", 1)));
    }

    private static String tamper(String json, String field, Object value) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper =
                new com.fasterxml.jackson.databind.ObjectMapper();
        Map<String, Object> tree = mapper.readValue(
                json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
        tree.put(field, value);
        return mapper.writeValueAsString(tree);
    }

    @Test
    void aggregateRecomputesTheCorpusFromPublishedEntries() {
        ReplayHarness.CorpusReport first = harness.replayWithoutManifest(
                List.of(replay("a", List.of(failed("A")), List.of(failed("A")))));
        ReplayHarness.CorpusReport second = harness.replayWithoutManifest(
                List.of(replay("b", List.of(failed("B")), List.of(failed("B")))));

        ReplayHarness.CorpusReport merged = harness.aggregate(List.of(first, second));

        assertEquals(2, merged.replays());
        assertEquals(2, merged.recall().failureEvents());
        assertEquals(2, merged.recall().caughtFailureEvents());
        assertEquals(ReplayHarness.NO_MANIFEST, merged.corpusManifestSha256());
        assertFalse(merged.recall().minimumCorpusSizeMet());
        assertThrows(IllegalArgumentException.class, () -> harness.aggregate(List.of(first, first)));
        assertThrows(IllegalArgumentException.class, () -> harness.aggregate(List.of()));
    }

    @Test
    void aggregateAppliesTheManifestHashAndFloor() {
        ReplayHarness.CorpusReport first = harness.replayWithoutManifest(
                List.of(replay("a", List.of(failed("A")), List.of(failed("A")))));
        ReplayHarness.CorpusReport second = harness.replayWithoutManifest(
                List.of(replay("b", List.of(failed("B")), List.of(failed("B")))));

        ReplayHarness.CorpusReport merged =
                harness.aggregate(manifest(entry("a"), entry("b")), List.of(second, first));

        assertNotEquals(ReplayHarness.NO_MANIFEST, merged.corpusManifestSha256());
        assertEquals("a", merged.entries().get(0).corpusEntry().commit());
        assertEquals("b", merged.entries().get(1).corpusEntry().commit());
        assertFalse(merged.recall().minimumCorpusSizeMet());
        assertThrows(
                IllegalArgumentException.class,
                () -> harness.aggregate(manifest(entry("a")), List.of(second)));
    }

    @Test
    void fullReplayRequiresEveryManifestEntryExactlyOnce() {
        CorpusManifest two = manifest(entry("a"), entry("b"));
        ReplayHarness.ReplayEntry a = replay("a", List.of(), List.of());
        ReplayHarness.ReplayEntry b = replay("b", List.of(), List.of());

        assertThrows(
                IllegalArgumentException.class, () -> harness.replay(two, List.of(a)));
        assertThrows(
                IllegalArgumentException.class,
                () -> harness.replay(manifest(entry("a")), List.of(a, b)));
        assertThrows(
                IllegalArgumentException.class,
                () -> harness.replay(manifest(entry("a")), List.of(a, a)));
    }

    @Test
    void partialReplayAcceptsASubsetOfTheManifest() {
        CorpusManifest two = manifest(entry("a"), entry("b"));
        ReplayHarness.CorpusReport report = harness.replayPartial(
                two, List.of(replay("b", List.of(failed("B")), List.of(failed("B")))));

        assertEquals(1, report.replays());
        assertEquals("b", report.entries().get(0).corpusEntry().commit());
        assertThrows(
                IllegalArgumentException.class,
                () -> harness.replayPartial(two, List.of(replay("c", List.of(), List.of()))));
    }

    @Test
    void reportJsonRoundTrips() {
        ReplayHarness.ReplayEntry replay = new ReplayHarness.ReplayEntry(
                entry("a"),
                List.of(skipped("A")),
                List.of(failed("A"), failed("B")),
                List.of(passed("B")),
                Map.of(id("A"), ShadowComparison.FalseNegativeCategory.INFRASTRUCTURE));

        ReplayHarness.CorpusReport report = harness.replay(manifest(entry("a")), List.of(replay));
        String json = report.toJson();

        assertEquals(report, ReplayHarness.CorpusReport.fromJson(json));
        assertTrue(json.contains("\"corpusManifestSha256\""), json);
        assertTrue(json.contains("\"publication\""), json);
        // Protocol §7 shape: the recall block is flat next to the corpus fields.
        assertTrue(json.contains("\"failureEvents\""), json);
        assertFalse(json.contains("\"recall\":{"), json);
    }

    @Test
    void categoryMapIsCompleteAndInEnumOrder() {
        ReplayHarness.CorpusReport report = harness.replayWithoutManifest(
                List.of(replay("a", List.of(), List.of(failed("A")))));

        assertEquals(
                List.of(
                        ShadowComparison.FalseNegativeCategory.FLAKY,
                        ShadowComparison.FalseNegativeCategory.INFRASTRUCTURE,
                        ShadowComparison.FalseNegativeCategory.MISSED_DEPENDENCY,
                        ShadowComparison.FalseNegativeCategory.UNEXPLAINED),
                new ArrayList<>(report.recall().falseNegatives().keySet()));
    }

    @Test
    void manifestHashIsStableAndFormatIndependent() {
        String compact = """
                {"schemaVersion":"1.0","entries":[],"samplingRule":"rule",
                 "window":{"from":"2025-01-01T00:00:00Z","to":"2025-12-31T23:59:59Z"},
                 "minimumCorpusSize":300,"notes":""}
                """;
        String pretty = """
                {
                  "schemaVersion": "1.0",
                  "entries": [],
                  "samplingRule": "rule",
                  "window": {
                    "from": "2025-01-01T00:00:00Z",
                    "to": "2025-12-31T23:59:59Z"
                  },
                  "minimumCorpusSize": 300,
                  "notes": ""
                }
                """;
        String fromCompact = harness.replay(
                CorpusManifest.fromJson(compact), List.of()).corpusManifestSha256();
        String fromPretty = harness.replay(
                CorpusManifest.fromJson(pretty), List.of()).corpusManifestSha256();
        String different = harness.replay(
                manifest(entry("a")), List.of(replay("a", List.of(), List.of())))
                .corpusManifestSha256();

        assertEquals(fromCompact, fromPretty);
        assertNotEquals(fromCompact, different);
        assertTrue(fromCompact.matches("[0-9a-f]{64}"), fromCompact);
    }

    @Test
    void withoutManifestUsesTheSentinel() {
        ReplayHarness.CorpusReport report = harness.replayWithoutManifest(
                List.of(replay("a", List.of(failed("A")), List.of(failed("A")))));

        assertEquals(ReplayHarness.NO_MANIFEST, report.corpusManifestSha256());
        assertFalse(report.recall().minimumCorpusSizeMet());
    }

    @Test
    void emptyReplayHasNoEvidence() {
        ReplayHarness.CorpusReport report = harness.replayWithoutManifest(List.of());

        assertEquals(0, report.replays());
        assertEquals(0, report.recall().failureEvents());
        assertEquals(1.0, report.recall().recallPointEstimate());
        assertEquals(0.0, report.recall().recallLowerBound95());
        assertFalse(report.recall().boundMet());
    }

    @Test
    void unreproducedFailuresAreSurfacedButNotFalseNegatives() {
        ReplayHarness.ReplayEntry replay = replay(
                "a", List.of(passed("A")), List.of(failed("A")));

        ReplayHarness.EntryOutcome outcome = harness.compare(replay);

        assertEquals(1, outcome.comparison().unreproducedFailures());
        assertEquals(0, outcome.comparison().falseNegatives().size());
        assertEquals(0, harness.replay(manifest(entry("a")), List.of(replay))
                .recall().failureEvents());
    }

    @Test
    void rejectsNullInputs() {
        assertThrows(IllegalArgumentException.class, () -> harness.replay(null, List.of()));
        assertThrows(
                IllegalArgumentException.class, () -> harness.replay(manifest(), null));
        assertThrows(
                IllegalArgumentException.class,
                () -> harness.replay(
                        manifest(entry("a")),
                        java.util.Collections.singletonList((ReplayHarness.ReplayEntry) null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> harness.replayWithoutManifest(null));
        assertThrows(IllegalArgumentException.class, () -> harness.compare(null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ReplayHarness.ReplayEntry(null, List.of(), List.of()));
    }
}
