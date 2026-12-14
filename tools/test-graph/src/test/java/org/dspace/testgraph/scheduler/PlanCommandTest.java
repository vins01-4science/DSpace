package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlanCommandTest {

    private static final String INDEX_VERSION =
            "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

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
            rc = PlanCommand.run(args, o, e);
        }
        return new Cli(rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void buildsPlanFromModuleUtAndItCsvLines() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(
                        new PlanCommand.Selection(
                                "dspace-api", "org.dspace.core.ContextTest", "org.dspace.core.ContextIT"),
                        new PlanCommand.Selection(
                                "dspace-server-webapp", "org.dspace.app.rest.ItemRestTest", "")),
                "abc123",
                "def456",
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals("abc123", plan.commit());
        assertEquals("def456", plan.baseSha());
        assertEquals(INDEX_VERSION, plan.indexVersion());
        assertEquals(FallbackReason.NONE, plan.fallbackReason());
        assertEquals(1, plan.waves().size());
        assertEquals(
                List.of(
                        new TestIdentity("dspace-api", "org.dspace.core.ContextTest"),
                        new TestIdentity("dspace-api", "org.dspace.core.ContextIT"),
                        new TestIdentity("dspace-server-webapp", "org.dspace.app.rest.ItemRestTest")),
                plan.waves().get(0).candidates().stream()
                        .map(ExecutionCandidate::identity)
                        .toList());
    }

    @Test
    void duplicateUtAndItSelectionsMergeIntoOneIntegrationCandidate() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(
                        new PlanCommand.Selection("dspace-api", "org.dspace.SameTest", ""),
                        new PlanCommand.Selection("dspace-api", "", "org.dspace.SameTest"),
                        new PlanCommand.Selection("dspace-api", "org.dspace.SameTest", "")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        List<ExecutionCandidate> candidates = plan.waves().get(0).candidates();

        assertEquals(1, candidates.size());
        assertEquals(TestType.INTEGRATION, candidates.get(0).testType());
        assertEquals(new TestIdentity("dspace-api", "org.dspace.SameTest"), candidates.get(0).identity());
    }

    @Test
    void sameClassNameInTwoModulesStaysTwoCandidates() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(
                        new PlanCommand.Selection("dspace-api", "org.dspace.SharedTest", ""),
                        new PlanCommand.Selection("dspace-other", "org.dspace.SharedTest", "")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals(2, plan.waves().get(0).candidates().size());
    }

    @Test
    void emptySelectionProducesEmptyWaves() {
        ExecutionPlan plan =
                PlanCommand.buildPlan(List.of(), "abc123", null, INDEX_VERSION, FallbackReason.NONE);

        assertEquals(List.of(), plan.waves());
    }

    @Test
    void rejectsMissingCommit() {
        assertThrows(
                IllegalArgumentException.class,
                () -> PlanCommand.buildPlan(
                        List.of(), null, null, INDEX_VERSION, FallbackReason.NONE));
    }

    @Test
    void rejectsMissingIndexVersion() {
        assertThrows(
                IllegalArgumentException.class,
                () -> PlanCommand.buildPlan(List.of(), "abc123", null, null, FallbackReason.NONE));
    }

    @Test
    void rejectsMalformedIndexVersion() {
        assertThrows(
                IllegalArgumentException.class,
                () -> PlanCommand.buildPlan(
                        List.of(), "abc123", null, "banana", FallbackReason.NONE));
    }

    @Test
    void rejectsInvalidTestClassName() {
        assertThrows(
                IllegalArgumentException.class,
                () -> PlanCommand.buildPlan(
                        List.of(new PlanCommand.Selection("dspace-api", "not a class", "-")),
                        "abc123",
                        null,
                        INDEX_VERSION,
                        FallbackReason.NONE));
    }

    @Test
    void readsSelectionCsvFromFiles() throws Exception {
        Path ut = tmp.resolve("ut-fqcn.csv");
        Path it = tmp.resolve("it-fqcn.csv");
        Files.writeString(ut, "org.dspace.A,org.dspace.B\n");
        Files.writeString(it, "org.dspace.C\n");

        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection", "dspace-api:@" + ut + ":@" + it);

        assertEquals(0, cli.rc(), cli.err());
        ExecutionPlan plan = new PlanSerializer().deserialize(cli.out().trim());
        assertEquals(
                List.of("org.dspace.A", "org.dspace.B", "org.dspace.C"),
                plan.waves().get(0).candidates().stream()
                        .map(ExecutionCandidate::testClass)
                        .toList());
    }

    @Test
    void writesJsonToOutFile() throws Exception {
        Path out = tmp.resolve("plan.json");

        Cli cli = run(
                "--commit", "abc123",
                "--base", "def456",
                "--index-version", INDEX_VERSION,
                "--selection", "dspace-api:org.dspace.A:-",
                "--out", out.toString());

        assertEquals(0, cli.rc(), cli.err());
        assertEquals("", cli.out());
        String json = Files.readString(out);
        assertTrue(json.endsWith("\n"));
        ExecutionPlan plan = new PlanSerializer().deserialize(json);
        assertEquals("abc123", plan.commit());
    }

    @Test
    void cliJsonRoundTripsThroughPlanSerializer() {
        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection", "dspace-api:org.dspace.A:-");

        assertEquals(0, cli.rc(), cli.err());
        ExecutionPlan plan = new PlanSerializer().deserialize(cli.out().trim());
        assertEquals(
                new PlanSerializer().serialize(plan),
                cli.out().trim());
    }

    @Test
    void fallbackReasonIsPartOfTheEmittedPlan() {
        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--fallback", "GRAPH_UNAVAILABLE");

        assertEquals(0, cli.rc(), cli.err());
        ExecutionPlan plan = new PlanSerializer().deserialize(cli.out().trim());
        assertEquals(FallbackReason.GRAPH_UNAVAILABLE, plan.fallbackReason());
        assertEquals(List.of(), plan.waves());
    }

    @Test
    void outputWriteFailureReturnsOne() {
        Path unwritable = tmp.resolve("absent-dir").resolve("plan.json");

        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection", "dspace-api:org.dspace.A:-",
                "--out", unwritable.toString());

        assertEquals(1, cli.rc(), cli.err());
        assertTrue(cli.err().contains("PlanCommand"), cli.err());
        assertEquals("", cli.out());
    }

    @Test
    void rejectsUnknownOption() {
        Cli cli = run("--commit", "abc123", "--nope");

        assertEquals(2, cli.rc());
        assertTrue(cli.err().contains("--nope"), cli.err());
        assertEquals("", cli.out());
    }

    @Test
    void rejectsOptionWithoutValue() {
        Cli cli = run("--commit");

        assertEquals(2, cli.rc());
        assertEquals("", cli.out());
    }

    @Test
    void rejectsMalformedSelectionTriple() {
        Cli cli = run("--commit", "abc123", "--index-version", INDEX_VERSION, "--selection", "dspace-api");

        assertEquals(2, cli.rc());
        assertTrue(cli.err().contains("--selection"), cli.err());
        assertEquals("", cli.out());
    }

    @Test
    void rejectsMissingSelectionFile() {
        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection", "dspace-api:@" + tmp.resolve("absent.csv") + ":-");

        assertEquals(2, cli.rc());
        assertTrue(cli.err().contains("absent.csv"), cli.err());
        assertEquals("", cli.out());
    }

    @Test
    void rejectsInvalidIndexVersionAtTheCli() {
        Cli cli = run("--commit", "abc123", "--index-version", "nope");

        assertEquals(2, cli.rc());
        assertTrue(cli.err().contains("indexVersion"), cli.err());
        assertEquals("", cli.out());
    }

    // ------------------------------------------------- module identity (4.2-TM)

    private static List<TestIdentity> identities(ExecutionPlan plan) {
        return plan.waves().get(0).candidates().stream()
                .map(ExecutionCandidate::identity)
                .toList();
    }

    @Test
    void graphSelectionCarriesModuleWithoutSidecars() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(),
                List.of(new PlanCommand.GraphSelection("dspace-api", "org.dspace.core.ContextTest")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals(
                List.of(new TestIdentity("dspace-api", "org.dspace.core.ContextTest")),
                identities(plan));
        assertEquals(TestType.UNIT, plan.waves().get(0).candidates().get(0).testType());
    }

    @Test
    void graphSelectionClassifiesIntegrationBySimpleName() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(),
                List.of(
                        new PlanCommand.GraphSelection("dspace-api", "org.dspace.core.ContextIT"),
                        new PlanCommand.GraphSelection("dspace-api", "org.dspace.core.FooITCase"),
                        new PlanCommand.GraphSelection("dspace-api", "org.dspace.core.ITFoo"),
                        new PlanCommand.GraphSelection("dspace-api", "org.dspace.core.PlainTest")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals(
                Map.of(
                        "org.dspace.core.ContextIT", TestType.INTEGRATION,
                        "org.dspace.core.FooITCase", TestType.INTEGRATION,
                        "org.dspace.core.ITFoo", TestType.INTEGRATION,
                        "org.dspace.core.PlainTest", TestType.UNIT),
                plan.waves().get(0).candidates().stream()
                        .collect(Collectors.toMap(
                                ExecutionCandidate::testClass, ExecutionCandidate::testType)));
    }

    @Test
    void graphSelectionStripsMethodSuffix() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(),
                List.of(new PlanCommand.GraphSelection(
                        "dspace-api", "org.dspace.core.ContextTest.testOne")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals(
                List.of(new TestIdentity("dspace-api", "org.dspace.core.ContextTest")),
                identities(plan));
    }

    @Test
    void graphSelectionUnknownModuleFallsBackToSidecar() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(new PlanCommand.Selection(
                        "dspace-api", "org.dspace.core.ContextTest", "")),
                List.of(new PlanCommand.GraphSelection("-", "org.dspace.core.ContextTest")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals(
                List.of(new TestIdentity("dspace-api", "org.dspace.core.ContextTest")),
                identities(plan));
    }

    @Test
    void graphSelectionUnknownModuleWithoutSidecarIsUnmapped() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(),
                List.of(new PlanCommand.GraphSelection("", "org.dspace.core.OrphanTest")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals(
                List.of(new TestIdentity(PlanCommand.UNMAPPED_MODULE, "org.dspace.core.OrphanTest")),
                identities(plan));
    }

    @Test
    void graphSelectionWithModuleDoesNotDuplicateIntoASidecarModule() {
        ExecutionPlan plan = PlanCommand.buildPlan(
                List.of(new PlanCommand.Selection(
                        "dspace-other", "org.dspace.core.ContextTest", "")),
                List.of(new PlanCommand.GraphSelection(
                        "dspace-api", "org.dspace.core.ContextTest")),
                "abc123",
                null,
                INDEX_VERSION,
                FallbackReason.NONE);

        assertEquals(
                List.of(new TestIdentity("dspace-api", "org.dspace.core.ContextTest")),
                identities(plan));
    }

    @Test
    void cliReadsGraphSelectionFile() throws Exception {
        Path graph = tmp.resolve("selection.tsv");
        Files.writeString(graph, "# module-tagged TestGraph output\n"
                + "dspace-api\torg.dspace.core.ContextTest.testOne\n"
                + "dspace-server-webapp\torg.dspace.app.rest.ItemRestIT\n");

        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection-graph", graph.toString());

        assertEquals(0, cli.rc(), cli.err());
        ExecutionPlan plan = new PlanSerializer().deserialize(cli.out().trim());
        assertEquals(
                List.of(
                        new TestIdentity("dspace-api", "org.dspace.core.ContextTest"),
                        new TestIdentity("dspace-server-webapp", "org.dspace.app.rest.ItemRestIT")),
                identities(plan));
    }

    @Test
    void cliFallsBackToSidecarForModulelessGraphLines() throws Exception {
        Path graph = tmp.resolve("plain.csv");
        // `impacted --csv` output: plain Class.method tokens, no module.
        Files.writeString(graph, "org.dspace.core.ContextTest.testOne\n");
        Path ut = tmp.resolve("ut-fqcn.csv");
        Files.writeString(ut, "org.dspace.core.ContextTest\n");

        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection-graph", graph.toString(),
                "--selection", "dspace-api:@" + ut + ":-");

        assertEquals(0, cli.rc(), cli.err());
        ExecutionPlan plan = new PlanSerializer().deserialize(cli.out().trim());
        assertEquals(
                List.of(new TestIdentity("dspace-api", "org.dspace.core.ContextTest")),
                identities(plan));
    }

    @Test
    void cliReadsRefineTextOutputWithMethodMetadata() throws Exception {
        Path graph = tmp.resolve("refine.txt");
        // refine's non-CSV output appends the touched methods: "  -> [m1, m2]".
        // The bare-class row pins that the metadata is stripped explicitly, not
        // only as a side effect of dropping a method segment.
        Files.writeString(graph,
                "  dspace-api\torg.dspace.core.ContextTest.testOne  -> [testOne]\n"
                        + "  dspace-api\torg.dspace.core.BareTest  -> [testOne]\n"
                        + "  org.dspace.core.PlainTest.testTwo  -> [testTwo]\n");

        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection-graph", graph.toString(),
                "--selection", "dspace-api:org.dspace.core.PlainTest:-");

        assertEquals(0, cli.rc(), cli.err());
        ExecutionPlan plan = new PlanSerializer().deserialize(cli.out().trim());
        assertEquals(
                List.of(
                        new TestIdentity("dspace-api", "org.dspace.core.BareTest"),
                        new TestIdentity("dspace-api", "org.dspace.core.ContextTest"),
                        new TestIdentity("dspace-api", "org.dspace.core.PlainTest")),
                identities(plan));
    }

    @Test
    void cliRejectsInvalidClassInGraphFile() throws Exception {
        Path graph = tmp.resolve("bad.tsv");
        Files.writeString(graph, "dspace-api\tnot a class\n");

        Cli cli = run(
                "--commit", "abc123",
                "--index-version", INDEX_VERSION,
                "--selection-graph", graph.toString());

        assertEquals(2, cli.rc());
        assertTrue(cli.err().contains("not a class"), cli.err());
    }

    @Test
    void helpReturnsZeroAndPrintsUsage() {
        Cli cli = run("--help");

        assertEquals(0, cli.rc());
        assertTrue(cli.out().contains("PlanCommand"), cli.out());
        assertFalse(cli.out().isBlank());
        assertEquals("", cli.err());
    }
}
