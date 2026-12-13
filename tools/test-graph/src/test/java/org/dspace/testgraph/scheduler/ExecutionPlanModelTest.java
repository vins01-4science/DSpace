package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionPlanModelTest {

    @Test
    void enumsContainExpectedValues() {
        assertEquals(2, TestType.values().length);
        assertNotNull(TestType.UNIT);
        assertNotNull(TestType.INTEGRATION);

        assertTrue(ImpactReason.values().length >= 4);
        assertNotNull(ImpactReason.DIRECT_CLASS_CHANGE);
        assertNotNull(ImpactReason.DIRECT_CHANGE);
        assertNotNull(ImpactReason.TRANSITIVE_DEPENDENCY);
        assertNotNull(ImpactReason.RESOURCE_OR_CONFIG_CHANGE);
        assertEquals(ImpactCategory.DIRECT, ImpactReason.DIRECT_CHANGE.category());
        assertEquals(ImpactCategory.DIRECT, ImpactReason.DIRECT_CLASS_CHANGE.category());
        assertEquals(ImpactCategory.TRANSITIVE, ImpactReason.TRANSITIVE_DEPENDENCY.category());
        assertEquals(ImpactCategory.RESOURCE, ImpactReason.RESOURCE_OR_CONFIG_CHANGE.category());

        assertTrue(FallbackReason.values().length >= 3);
        assertNotNull(FallbackReason.NONE);
        assertNotNull(FallbackReason.GRAPH_UNAVAILABLE);
        assertNotNull(FallbackReason.GLOBAL_CONFIG_CHANGED);

        assertEquals(3, Confidence.values().length);
        assertNotNull(Confidence.HIGH);
        assertNotNull(Confidence.MEDIUM);
        assertNotNull(Confidence.LOW);

        assertNotNull(ExecutionStrategy.SINGLE_PASS);
        assertNotNull(ExecutionStrategy.SPECULATIVE);
        assertNotNull(WaveType.SINGLE_PASS);
    }

    @Test
    void executionCandidateSupportsDeterministicSortingByModuleTestTypeImpactCategoryThenTestClass() {
        ExecutionCandidate c1 = new ExecutionCandidate(
                "dspace-api",
                "org.dspace.content.ItemServiceTest",
                TestType.UNIT,
                ImpactReason.DIRECT_CLASS_CHANGE,
                100L);
        ExecutionCandidate c2 = new ExecutionCandidate(
                "dspace-api",
                "org.dspace.authorize.AuthorizeServiceTest",
                TestType.UNIT,
                ImpactReason.TRANSITIVE_DEPENDENCY,
                50L);
        ExecutionCandidate c3 = new ExecutionCandidate(
                "dspace-server-webapp",
                "org.dspace.app.rest.ItemRestControllerIT",
                TestType.INTEGRATION,
                ImpactReason.RESOURCE_OR_CONFIG_CHANGE,
                2000L);

        List<ExecutionCandidate> sorted = List.of(c3, c1, c2).stream()
                .sorted(ExecutionCandidate.DETERMINISTIC_ORDER)
                .toList();

        assertEquals(List.of(c1, c2, c3), sorted);
    }

    @Test
    void executionCandidateCarriesOptionalSchedulingMetadata() {
        ExecutionCandidate candidate = new ExecutionCandidate(
                "dspace-api",
                "org.dspace.content.ItemServiceTest",
                TestType.UNIT,
                ImpactReason.TRANSITIVE_DEPENDENCY,
                3,
                0.42d,
                Confidence.LOW,
                99L);

        assertEquals(3, candidate.priority());
        assertEquals(0.42d, candidate.riskScore());
        assertEquals(Confidence.LOW, candidate.confidence());
        assertEquals(ImpactCategory.TRANSITIVE, candidate.impactCategory());
        assertEquals(99L, candidate.estimatedDurationMs());
    }

    @Test
    void executionCandidateIdentityIsModuleAndTestClass() {
        ExecutionCandidate unit = new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.DIRECT_CHANGE, 10L);
        ExecutionCandidate integration = new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.INTEGRATION,
                ImpactReason.DIRECT_CHANGE, 10L);
        ExecutionCandidate sameIdentityDifferentMetadata = new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.TRANSITIVE_DEPENDENCY, 500L);

        assertEquals(new TestIdentity("dspace-api", "org.dspace.content.ItemServiceTest"), unit.identity());
        assertEquals(unit.identity(), integration.identity(),
                "test type is an execution attribute, not part of identity");
        assertEquals(unit.identity(), sameIdentityDifferentMetadata.identity());
    }

    @Test
    void executionCandidateRejectsBlankModuleOrTestClass() {
        assertThrows(IllegalArgumentException.class, () -> new ExecutionCandidate(
                "dspace-api", "   ", TestType.UNIT, ImpactReason.DIRECT_CHANGE, 10L));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionCandidate(
                "   ", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.DIRECT_CHANGE, 10L));
    }

    @Test
    void executionCandidateRejectsInvalidOptionalMetadata() {
        assertThrows(IllegalArgumentException.class, () -> new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.DIRECT_CHANGE, -1, 0.1d, Confidence.HIGH, 10L));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.DIRECT_CHANGE, 1, -0.1d, Confidence.HIGH, 10L));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.DIRECT_CHANGE, 1, 0.1d, Confidence.HIGH, -1L));
    }

    @Test
    void executionWaveSortsCandidatesDeterministicallyAndIsImmutable() {
        ExecutionCandidate c1 = new ExecutionCandidate(
                "dspace-api",
                "org.dspace.content.ItemServiceTest",
                TestType.UNIT,
                ImpactReason.DIRECT_CLASS_CHANGE,
                100L);
        ExecutionCandidate c2 = new ExecutionCandidate(
                "dspace-api",
                "org.dspace.authorize.AuthorizeServiceTest",
                TestType.UNIT,
                ImpactReason.TRANSITIVE_DEPENDENCY,
                50L);

        ExecutionWave wave = new ExecutionWave(1, WaveType.SINGLE_PASS, List.of(c1, c2));

        assertEquals(1, wave.id());
        assertEquals(WaveType.SINGLE_PASS, wave.type());
        assertEquals(List.of(c1, c2), wave.candidates());
        assertThrows(UnsupportedOperationException.class, () -> wave.candidates().add(c1));

        ExecutionWave convenience = new ExecutionWave(2, List.of());
        assertEquals(2, convenience.id());
        assertEquals(WaveType.SINGLE_PASS, convenience.type());
    }

    @Test
    void deterministicOrderIsTotalAndConsistentWithEquals() {
        List<ExecutionCandidate> candidates = List.of(
                new ExecutionCandidate("dspace-api", "A", TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE, 1, 0.1d, Confidence.HIGH, 10L),
                new ExecutionCandidate("dspace-api", "A", TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE, 1, 0.1d, Confidence.HIGH, 20L),
                new ExecutionCandidate("dspace-api", "A", TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE, 2, 0.1d, Confidence.HIGH, 10L),
                new ExecutionCandidate("dspace-api", "A", TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE, 1, 0.2d, Confidence.HIGH, 10L),
                new ExecutionCandidate("dspace-api", "A", TestType.UNIT,
                        ImpactReason.DIRECT_CHANGE, 1, 0.1d, Confidence.LOW, 10L),
                new ExecutionCandidate("dspace-api", "A", TestType.UNIT,
                        ImpactReason.TRANSITIVE_DEPENDENCY, 1, 0.1d, Confidence.HIGH, 10L),
                new ExecutionCandidate("dspace-api", "A", TestType.INTEGRATION,
                        ImpactReason.DIRECT_CHANGE, 1, 0.1d, Confidence.HIGH, 10L));

        for (ExecutionCandidate left : candidates) {
            for (ExecutionCandidate right : candidates) {
                assertEquals(
                        left.equals(right),
                        ExecutionCandidate.DETERMINISTIC_ORDER.compare(left, right) == 0,
                        () -> "compare==0 must match equals for " + left + " vs " + right);
            }
        }

        List<ExecutionCandidate> sorted = candidates.stream()
                .sorted(ExecutionCandidate.DETERMINISTIC_ORDER)
                .toList();
        List<ExecutionCandidate> reversedInput = new ArrayList<>(candidates);
        Collections.reverse(reversedInput);

        assertEquals(sorted, reversedInput.stream()
                .sorted(ExecutionCandidate.DETERMINISTIC_ORDER)
                .toList());
    }

    @Test
    void executionPlanCarriesSpecMetadataAndRoundTripsThroughJackson() throws Exception {
        ExecutionCandidate c1 = new ExecutionCandidate(
                "dspace-api",
                "org.dspace.content.ItemServiceTest",
                TestType.UNIT,
                ImpactReason.DIRECT_CLASS_CHANGE,
                120L);
        ExecutionWave wave = new ExecutionWave(1, WaveType.SINGLE_PASS, List.of(c1));
        ExecutionPlan plan = ExecutionPlan.of(
                "1.0",
                "abc123",
                "def456",
                "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                ExecutionStrategy.SINGLE_PASS,
                Confidence.HIGH,
                FallbackReason.NONE,
                List.of(wave));

        assertEquals("1.0", plan.schemaVersion());
        assertEquals("abc123", plan.commit());
        assertEquals("def456", plan.baseSha());
        assertEquals("sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", plan.indexVersion());
        assertEquals(ExecutionStrategy.SINGLE_PASS, plan.strategy());
        assertEquals(Confidence.HIGH, plan.confidence());
        assertEquals(FallbackReason.NONE, plan.fallbackReason());
        assertEquals(List.of(wave), plan.waves());
        assertNull(plan.planId());
        assertNull(plan.createdAt());

        ExecutionPlan withRuntime = plan.withRuntimeMetadata("plan-1", "2026-12-13T00:00:00Z");
        assertEquals("plan-1", withRuntime.planId());
        assertEquals("2026-12-13T00:00:00Z", withRuntime.createdAt());
        assertEquals(plan, withRuntime, "runtime metadata is excluded from plan equality");

        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(plan);
        ExecutionPlan deserialized = mapper.readValue(json, ExecutionPlan.class);

        assertEquals(plan, deserialized);
    }
}
