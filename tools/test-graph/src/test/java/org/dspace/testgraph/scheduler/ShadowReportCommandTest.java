package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link ShadowReportCommand}: results-file consumption, exit codes,
 * report and summary publication, manifest entry selection and fail-closed
 * input handling.
 */
class ShadowReportCommandTest {

    @TempDir
    Path tmp;

    private record Cli(int rc, String out, String err) {
    }

    private static Cli run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc;
        try (PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
                PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            rc = ShadowReportCommand.run(args, o, e);
        }
        return new Cli(rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Path write(String name, String content) throws IOException {
        Path file = tmp.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    private static String row(String testClass, String state, int exitCode, String message) {
        return "{\"module\":\"dspace-api\",\"testClass\":\"" + testClass + "\","
                + "\"state\":\"" + state + "\",\"exitCode\":" + exitCode
                + ",\"durationMs\":10,\"failureMessage\":"
                + (message == null ? "null" : "\"" + message + "\"") + "}";
    }

    private static String rows(String... rows) {
        return "[" + String.join(",", rows) + "]";
    }

    private static final String FAILED_A = row("org.dspace.A", "FAILED", 1, "boom");
    private static final String DONE_A = row("org.dspace.A", "DONE", 0, null);
    private static final String SKIPPED_A = row("org.dspace.A", "SKIPPED", 0, null);
    private static final String DONE_B = row("org.dspace.B", "DONE", 0, null);

    private static CorpusManifest.CorpusEntry entry(String commit) {
        return new CorpusManifest.CorpusEntry(commit, 42, "2025-06-01T12:00:00Z");
    }

    private static CorpusManifest manifest(CorpusManifest.CorpusEntry... entries) {
        return new CorpusManifest(
                CorpusManifest.SCHEMA_VERSION,
                List.of(entries),
                "systematic every k-th merged PR",
                new CorpusManifest.Window("2025-01-01T00:00:00Z", "2025-12-31T23:59:59Z"),
                300,
                "replay corpus");
    }

    @Test
    void zeroFalseNegativesExitsZeroAndPublishesTheReport() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A, DONE_B));
        Path full = write("full.json", rows(FAILED_A, DONE_B));
        Path out = tmp.resolve("shadow-report.json");
        Path summary = tmp.resolve("shadow-summary.txt");

        Cli cli = run("--selective", selective.toString(), "--full", full.toString(),
                "--out", out.toString(), "--summary", summary.toString());

        assertEquals(ShadowReportCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertEquals(1, report.replays());
        assertEquals(ReplayHarness.NO_MANIFEST, report.corpusManifestSha256());
        assertEquals(1, report.recall().failureEvents());
        assertEquals(1, report.recall().caughtFailureEvents());
        assertEquals(1.0, report.recall().recallPointEstimate());
        assertEquals(ReplayHarness.BOUND_NOT_MET, report.recall().publication());
        String text = Files.readString(summary);
        assertTrue(text.contains("publication: bound not met"), text);
        assertTrue(text.contains("unexplained=0"), text);
    }

    @Test
    void unexplainedFalseNegativeExitsOne() throws IOException {
        Path selective = write("selective.json", rows(SKIPPED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path out = tmp.resolve("shadow-report.json");

        Cli cli = run("--selective", selective.toString(), "--full", full.toString(),
                "--out", out.toString());

        assertEquals(ShadowReportCommand.EXIT_BLOCKING_FALSE_NEGATIVES, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertEquals(
                1, report.recall().falseNegatives()
                        .get(ShadowComparison.FalseNegativeCategory.UNEXPLAINED));
        assertFalse(report.recall().zeroUnexplainedFalseNegatives());
        assertTrue(cli.out().contains("unexplained=1"), cli.out());
    }

    @Test
    void flakyRerunExitsZero() throws IOException {
        Path selective = write("selective.json", rows(SKIPPED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path rerun = write("rerun.json", rows(DONE_A));
        Path out = tmp.resolve("shadow-report.json");

        Cli cli = run("--selective", selective.toString(), "--full", full.toString(),
                "--rerun", rerun.toString(), "--out", out.toString());

        assertEquals(ShadowReportCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertEquals(1, report.recall().flakyExcluded());
        assertEquals(0, report.recall().failureEvents());
        assertEquals(0, report.recall().unexplainedFalseNegatives());
    }

    @Test
    void flakyTruePositiveIsExcludedAndExitsZero() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path rerun = write("rerun.json", rows(DONE_A));
        Path out = tmp.resolve("shadow-report.json");

        Cli cli = run("--selective", selective.toString(), "--full", full.toString(),
                "--rerun", rerun.toString(), "--out", out.toString());

        assertEquals(ShadowReportCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertEquals(0, report.recall().failureEvents());
        assertEquals(0, report.recall().caughtFailureEvents());
        assertEquals(1, report.recall().flakyTruePositives());
        assertTrue(report.recall().rerunEvidenceComplete());
    }

    @Test
    void missedDependencyIsBlocking() throws IOException {
        Path selective = write("selective.json", rows(SKIPPED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path rerun = write("rerun.json", rows(FAILED_A));
        Path causes = write("causes.json",
                "{\"dspace-api:org.dspace.A\":\"MISSED_DEPENDENCY\"}");
        Path out = tmp.resolve("shadow-report.json");

        Cli cli = run("--selective", selective.toString(), "--full", full.toString(),
                "--rerun", rerun.toString(), "--causes", causes.toString(),
                "--out", out.toString());

        // Explained, but still a selection defect: it blocks the exit code
        // and the published bound.
        assertEquals(ShadowReportCommand.EXIT_BLOCKING_FALSE_NEGATIVES, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertTrue(report.recall().zeroUnexplainedFalseNegatives());
        assertFalse(report.recall().zeroMissedDependencyFalseNegatives());
        assertFalse(report.recall().boundMet());
    }

    @Test
    void manifestEntryIsSelectedAndHashed() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path manifestFile = tmp.resolve("corpus.json");
        manifest(entry("a")).save(manifestFile);
        Path out = tmp.resolve("shadow-report.json");

        Cli cli = run("--selective", selective.toString(), "--full", full.toString(),
                "--manifest", manifestFile.toString(), "--out", out.toString());

        assertEquals(ShadowReportCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertFalse(ReplayHarness.NO_MANIFEST.equals(report.corpusManifestSha256()));
        assertEquals("a", report.entries().get(0).corpusEntry().commit());
    }

    @Test
    void commitLabelsALiveReplayWithoutManifest() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path out = tmp.resolve("shadow-report.json");

        Cli cli = run("--selective", selective.toString(), "--full", full.toString(),
                "--commit", " ABC123 ", "--out", out.toString());

        assertEquals(ShadowReportCommand.EXIT_SUCCESS, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertEquals("abc123", report.entries().get(0).corpusEntry().commit());
        assertEquals(ReplayHarness.NO_MANIFEST, report.corpusManifestSha256());
    }

    @Test
    void multipleManifestEntriesRequireAnExplicitCommit() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path manifestFile = tmp.resolve("corpus.json");
        manifest(entry("a"), entry("b")).save(manifestFile);
        Path out = tmp.resolve("shadow-report.json");

        Cli missing = run("--selective", selective.toString(), "--full", full.toString(),
                "--manifest", manifestFile.toString(), "--out", out.toString());
        assertEquals(ShadowReportCommand.EXIT_INVALID_INPUT, missing.rc());
        assertTrue(missing.err().contains("--commit is required"), missing.err());

        Cli unknown = run("--selective", selective.toString(), "--full", full.toString(),
                "--manifest", manifestFile.toString(), "--commit", "c",
                "--out", out.toString());
        assertEquals(ShadowReportCommand.EXIT_INVALID_INPUT, unknown.rc());

        Cli selected = run("--selective", selective.toString(), "--full", full.toString(),
                "--manifest", manifestFile.toString(), "--commit", " B ",
                "--out", out.toString());
        assertEquals(ShadowReportCommand.EXIT_SUCCESS, selected.rc(), selected.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(out));
        assertEquals("b", report.entries().get(0).corpusEntry().commit());
    }

    @Test
    void summaryStreamNeverMixesWithTheJson() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A));
        Path full = write("full.json", rows(FAILED_A));

        Cli toStdout = run("--selective", selective.toString(), "--full", full.toString());
        assertEquals(ShadowReportCommand.EXIT_SUCCESS, toStdout.rc(), toStdout.err());
        assertTrue(toStdout.out().trim().startsWith("{"), toStdout.out());
        ReplayHarness.CorpusReport.fromJson(toStdout.out());
        assertTrue(toStdout.err().contains("publication:"), toStdout.err());

        Path out = tmp.resolve("report.json");
        Cli withOut = run("--selective", selective.toString(), "--full", full.toString(),
                "--out", out.toString());
        assertEquals("", withOut.err());
        assertTrue(withOut.out().contains("publication:"), withOut.out());
        assertFalse(withOut.out().trim().startsWith("{"), withOut.out());
    }

    @Test
    void reportIsDeterministic() throws IOException {
        Path selective = write("selective.json", rows(SKIPPED_A, DONE_B));
        Path full = write("full.json", rows(FAILED_A, DONE_B));
        Path first = tmp.resolve("first.json");
        Path second = tmp.resolve("second.json");

        run("--selective", selective.toString(), "--full", full.toString(),
                "--out", first.toString());
        run("--selective", selective.toString(), "--full", full.toString(),
                "--out", second.toString());

        assertEquals(Files.readString(first), Files.readString(second));
    }

    @Test
    void conflictingOutputPathsAreRejected() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path out = tmp.resolve("same.txt");

        Cli same = run("--selective", selective.toString(), "--full", full.toString(),
                "--out", out.toString(), "--summary", out.toString());
        assertEquals(ShadowReportCommand.EXIT_INVALID_INPUT, same.rc());
        assertTrue(same.err().contains("--out and --summary"), same.err());

        Cli overwriteInput = run("--selective", selective.toString(), "--full", full.toString(),
                "--out", selective.toString());
        assertEquals(ShadowReportCommand.EXIT_INVALID_INPUT, overwriteInput.rc());
        assertTrue(overwriteInput.err().contains("must not overwrite an input"),
                overwriteInput.err());
        assertEquals(rows(FAILED_A), Files.readString(selective));
    }

    @Test
    void aggregatesPublishedReports() throws IOException {
        Path selectiveA = write("selective-a.json", rows(FAILED_A));
        Path fullA = write("full-a.json", rows(FAILED_A));
        Path selectiveB = write("selective-b.json", rows(DONE_B));
        Path fullB = write("full-b.json", rows(DONE_B, FAILED_A));
        Path first = tmp.resolve("first.json");
        Path second = tmp.resolve("second.json");
        assertEquals(ShadowReportCommand.EXIT_SUCCESS,
                run("--selective", selectiveA.toString(), "--full", fullA.toString(),
                        "--commit", "a", "--out", first.toString()).rc());
        assertEquals(ShadowReportCommand.EXIT_BLOCKING_FALSE_NEGATIVES,
                run("--selective", selectiveB.toString(), "--full", fullB.toString(),
                        "--commit", "b", "--out", second.toString()).rc());

        Path merged = tmp.resolve("merged.json");
        Cli cli = run("--aggregate", first.toString(), "--aggregate", second.toString(),
                "--out", merged.toString());

        assertEquals(ShadowReportCommand.EXIT_BLOCKING_FALSE_NEGATIVES, cli.rc(), cli.err());
        ReplayHarness.CorpusReport report =
                ReplayHarness.CorpusReport.fromJson(Files.readString(merged));
        assertEquals(2, report.replays());
        assertEquals(2, report.recall().failureEvents());
        assertEquals(1, report.recall().caughtFailureEvents());
        assertEquals(ReplayHarness.NO_MANIFEST, report.corpusManifestSha256());

        Cli mixed = run("--aggregate", first.toString(), "--selective", selectiveA.toString());
        assertEquals(ShadowReportCommand.EXIT_INVALID_INPUT, mixed.rc());
    }

    @Test
    void corpusFloorAndRerunEvidenceGateTheAggregateVerdict() throws IOException {
        ReplayHarness harness = new ReplayHarness();
        List<ReplayHarness.ReplayEntry> covered = new java.util.ArrayList<>();
        List<ReplayHarness.ReplayEntry> uncovered = new java.util.ArrayList<>();
        CorpusManifest.CorpusEntry[] manifestEntries = new CorpusManifest.CorpusEntry[368];
        for (int i = 0; i < 368; i++) {
            TestIdentity identity = new TestIdentity("dspace-api", "org.dspace.T" + i);
            CorpusManifest.CorpusEntry corpusEntry = entry("c" + i);
            manifestEntries[i] = corpusEntry;
            List<TestExecutionResult> failed =
                    List.of(TestExecutionResult.failed(identity, 1, 10, "boom"));
            List<TestExecutionResult> rerun =
                    List.of(TestExecutionResult.failed(identity, 1, 10, "boom"));
            covered.add(new ReplayHarness.ReplayEntry(corpusEntry, failed, failed, rerun));
            uncovered.add(new ReplayHarness.ReplayEntry(corpusEntry, failed, failed));
        }
        Path coveredFile = write(
                "covered.json", harness.replayWithoutManifest(covered).toJson());
        Path uncoveredFile = write(
                "uncovered.json", harness.replayWithoutManifest(uncovered).toJson());
        Path manifestFile = tmp.resolve("corpus.json");
        manifest(manifestEntries).save(manifestFile);

        Path published = tmp.resolve("published.json");
        Cli met = run("--aggregate", coveredFile.toString(),
                "--manifest", manifestFile.toString(), "--out", published.toString());
        assertEquals(ShadowReportCommand.EXIT_SUCCESS, met.rc(), met.err());
        ReplayHarness.CorpusReport metReport =
                ReplayHarness.CorpusReport.fromJson(Files.readString(published));
        assertTrue(metReport.recall().boundMet());
        assertTrue(metReport.recall().minimumCorpusSizeMet());
        assertTrue(metReport.recall().rerunEvidenceComplete());
        assertTrue(metReport.recall().publicationEligible());
        assertEquals(ReplayHarness.BOUND_MET, metReport.recall().publication());

        Path blocked = tmp.resolve("blocked.json");
        Cli noRerun = run("--aggregate", uncoveredFile.toString(),
                "--manifest", manifestFile.toString(), "--out", blocked.toString());
        assertEquals(ShadowReportCommand.EXIT_SUCCESS, noRerun.rc(), noRerun.err());
        ReplayHarness.CorpusReport blockedReport =
                ReplayHarness.CorpusReport.fromJson(Files.readString(blocked));
        // The statistical bound holds but rerun evidence is missing: no publication.
        assertTrue(blockedReport.recall().boundMet());
        assertFalse(blockedReport.recall().rerunEvidenceComplete());
        assertFalse(blockedReport.recall().publicationEligible());
        assertEquals(ReplayHarness.BOUND_NOT_MET, blockedReport.recall().publication());
    }

    @Test
    void helpExitsZero() {
        Cli cli = run("--help");

        assertEquals(ShadowReportCommand.EXIT_SUCCESS, cli.rc());
        assertTrue(cli.out().contains("Usage: ShadowReportCommand"), cli.out());
    }

    @Test
    void invalidInputsExitTwo() throws IOException {
        Path selective = write("selective.json", rows(FAILED_A));
        Path full = write("full.json", rows(FAILED_A));
        Path malformed = write("malformed.json", "[oops");
        Path noMessage = write("no-message.json", rows(row("org.dspace.A", "FAILED", 1, null)));
        Path badCauses = write("bad-causes.json",
                "{\"dspace-api:org.dspace.A\":\"NOT_A_CATEGORY\"}");
        Path badKey = write("bad-key.json", "{\"org.dspace.A\":\"FLAKY\"}");

        List<String[]> invalid = List.of(
                new String[] {"--full", full.toString()},
                new String[] {"--selective", selective.toString()},
                new String[] {"--selective", selective.toString(), "--full", full.toString(),
                        "--bogus"},
                new String[] {"--selective", selective.toString(), "--full", full.toString(),
                        "--out"},
                new String[] {"--selective", tmp.resolve("missing.json").toString(),
                        "--full", full.toString()},
                new String[] {"--selective", malformed.toString(), "--full", full.toString()},
                new String[] {"--selective", noMessage.toString(), "--full", full.toString()},
                new String[] {"--selective", selective.toString(), "--full", full.toString(),
                        "--causes", badCauses.toString()},
                new String[] {"--selective", selective.toString(), "--full", full.toString(),
                        "--causes", badKey.toString()});

        for (String[] args : invalid) {
            Cli cli = run(args);
            assertEquals(ShadowReportCommand.EXIT_INVALID_INPUT, cli.rc(),
                    String.join(" ", args) + " -> " + cli.out() + cli.err());
            assertTrue(cli.err().startsWith("ShadowReportCommand:"), cli.err());
        }
    }
}
