package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionPlanBuilderTest {

    private static final String INDEX_VERSION =
            "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void buildsSinglePassPlanFromModuleAndFqcnSelections() {
        ExecutionPlan plan = new ExecutionPlanBuilder()
                .commit("abc123")
                .baseSha("def456")
                .indexVersion(INDEX_VERSION)
                .add(TestType.UNIT, "dspace-api", "org.dspace.core.ContextTest")
                .add(TestType.INTEGRATION, "dspace-server-webapp", "org.dspace.app.rest.ItemRestIT")
                .build();

        assertEquals("1.0", plan.schemaVersion());
        assertEquals("abc123", plan.commit());
        assertEquals("def456", plan.baseSha());
        assertEquals(INDEX_VERSION, plan.indexVersion());
        assertEquals(ExecutionStrategy.SINGLE_PASS, plan.strategy());
        assertEquals(Confidence.HIGH, plan.confidence());
        assertEquals(FallbackReason.NONE, plan.fallbackReason());
        assertEquals(1, plan.waves().size());
        assertEquals(1, plan.waves().get(0).id());
        assertEquals(WaveType.SINGLE_PASS, plan.waves().get(0).type());
        assertEquals(
                List.of(
                        new TestIdentity("dspace-api", "org.dspace.core.ContextTest"),
                        new TestIdentity("dspace-server-webapp", "org.dspace.app.rest.ItemRestIT")),
                plan.waves().get(0).candidates().stream()
                        .map(ExecutionCandidate::identity)
                        .toList());
    }

    @Test
    void parsesUtAndItCsvForOneModule() {
        ExecutionPlan plan = new ExecutionPlanBuilder()
                .commit("abc123")
                .indexVersion(INDEX_VERSION)
                .addCsv(TestType.UNIT, "dspace-api", " B , A ,, ")
                .addCsv(TestType.INTEGRATION, "dspace-api", "C")
                .build();

        List<ExecutionCandidate> candidates = plan.waves().get(0).candidates();

        assertEquals(3, candidates.size());
        assertEquals(List.of("A", "B", "C"),
                candidates.stream().map(ExecutionCandidate::testClass).toList());
        assertEquals(TestType.INTEGRATION,
                candidates.stream()
                        .filter(candidate -> candidate.testClass().equals("C"))
                        .findFirst()
                        .orElseThrow()
                        .testType());
    }

    @Test
    void selectionOrderDoesNotChangeThePlan() {
        ExecutionPlan forward = new ExecutionPlanBuilder()
                .commit("abc123")
                .indexVersion(INDEX_VERSION)
                .add(TestType.UNIT, "dspace-api", "A")
                .add(TestType.UNIT, "dspace-api", "B")
                .build();
        ExecutionPlan backward = new ExecutionPlanBuilder()
                .commit("abc123")
                .indexVersion(INDEX_VERSION)
                .add(TestType.UNIT, "dspace-api", "B")
                .add(TestType.UNIT, "dspace-api", "A")
                .build();

        assertEquals(forward, backward);
    }

    @Test
    void mergesDuplicateSelectionsConservatively() {
        ExecutionPlan plan = new ExecutionPlanBuilder()
                .commit("abc123")
                .indexVersion(INDEX_VERSION)
                .add(TestType.UNIT, "dspace-api", "A")
                .add(TestType.INTEGRATION, "dspace-api", "A", ImpactReason.DIRECT_CLASS_CHANGE)
                .build();

        List<ExecutionCandidate> candidates = plan.waves().get(0).candidates();

        assertEquals(1, candidates.size());
        assertEquals(TestType.INTEGRATION, candidates.get(0).testType());
        assertEquals(ImpactReason.DIRECT_CLASS_CHANGE, candidates.get(0).impactReason());
    }

    @Test
    void emptySelectionBuildsPlanWithoutWaves() {
        ExecutionPlan plan = new ExecutionPlanBuilder()
                .commit("abc123")
                .indexVersion(INDEX_VERSION)
                .build();

        assertEquals(List.of(), plan.waves());
    }

    @Test
    void rejectsMissingCommit() {
        ExecutionPlanBuilder builder = new ExecutionPlanBuilder().indexVersion(INDEX_VERSION);

        assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    void rejectsMalformedIndexVersion() {
        ExecutionPlanBuilder builder = new ExecutionPlanBuilder()
                .commit("abc123")
                .indexVersion("banana");

        assertThrows(IllegalArgumentException.class, builder::build);
    }
}
