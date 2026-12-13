package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests the historical enrichment stage: known risk/priority values, flaky
 * deprioritization and deterministic ordering.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class RiskEnrichmentStageTest {

    private static final String MODULE = "dspace-api";
    private static final ExecutionState P = ExecutionState.DONE;
    private static final ExecutionState F = ExecutionState.FAILED;

    private static ExecutionCandidate candidate(String testClass, ImpactReason reason) {
        return new ExecutionCandidate(MODULE, testClass, TestType.UNIT, reason, 10L);
    }

    private static ExecutionCandidate candidate(String testClass) {
        return candidate(testClass, ImpactReason.DIRECT_CHANGE);
    }

    @Test
    void emptyHistoryUsesConservativeDefaultsWithoutCrashing() {
        RiskEnrichmentStage stage = new RiskEnrichmentStage(TestHistorySource.empty());

        RiskEnrichmentStage.Enrichment enrichment = stage.enrich(candidate("A"));

        assertFalse(enrichment.hasHistory());
        assertEquals(10L, enrichment.durationMs(),
                "no history: the candidate estimate is the duration fallback");
        // DIRECT impact 1.0; H, F and S default to 0.5:
        // 0.35 + 0.20*0.5 + 0.10*0.5 + 0.10*0.5.
        assertEquals(0.55, enrichment.riskScore(), 1e-12);
        assertEquals(0.55 / 1000.0, enrichment.priority(), 1e-12);
        assertFalse(enrichment.flaky());
        assertTrue(enrichment.flakyReasons().stream()
                .anyMatch(reason -> reason.contains("insufficient history")));
        assertEquals(enrichment, stage.enrich(candidate("A")), "must be deterministic");
    }

    @Test
    void unknownCriticalityUsesTheSameNeutralDefaultAsUnknownHistory() {
        assertEquals(0.5, RiskEnrichmentStage.DEFAULT_CRITICALITY, 1e-12);
        assertEquals(RiskScorer.DEFAULT_HISTORICAL_RISK, RiskEnrichmentStage.DEFAULT_CRITICALITY,
                1e-12,
                "every unknown signal must use the same neutral midpoint, never zero");
    }

    @Test
    void estimatedDurationIsTheDurationFallbackWithoutHistory() {
        RiskEnrichmentStage stage = new RiskEnrichmentStage(TestHistorySource.empty());
        ExecutionCandidate slow = new ExecutionCandidate(
                MODULE, "Slow", TestType.UNIT, ImpactReason.DIRECT_CHANGE, null, null,
                Confidence.MEDIUM, 5000L);
        ExecutionCandidate unknown = new ExecutionCandidate(
                MODULE, "Unknown", TestType.UNIT, ImpactReason.DIRECT_CHANGE, null, null,
                Confidence.MEDIUM, null);

        assertEquals(5000L, stage.enrich(slow).durationMs());
        assertEquals(0.55 / 5000.0, stage.enrich(slow).priority(), 1e-12);
        assertEquals(0L, stage.enrich(unknown).durationMs(),
                "no estimate and no history: the calculator floor applies");
        assertEquals(0.55 / 1000.0, stage.enrich(unknown).priority(), 1e-12);
    }

    @Test
    void historyFeedsDurationFailureRateAndRisk() {
        FakeTestHistorySource history = new FakeTestHistorySource()
                .withHistory(MODULE, "A", 4, 1, 2000.0, F);
        RiskEnrichmentStage stage = new RiskEnrichmentStage(history);

        RiskEnrichmentStage.Enrichment enrichment = stage.enrich(candidate("A"));

        assertTrue(enrichment.hasHistory());
        assertEquals(2000L, enrichment.durationMs());
        // H = 1.0 (latest failed), F = 0.25, S = 0.5:
        // 0.35 + 0.20 + 0.10*0.5 + 0.10*0.25.
        assertEquals(0.625, enrichment.riskScore(), 1e-12);
        assertEquals(0.625 / 2000.0, enrichment.priority(), 1e-12);
    }

    @Test
    void impactCategoryMapsToDirectAndIndirectSignals() {
        RiskEnrichmentStage stage = new RiskEnrichmentStage(TestHistorySource.empty());

        double direct = stage.enrich(candidate("D", ImpactReason.DIRECT_CHANGE)).riskScore();
        double transitive = stage.enrich(candidate("T", ImpactReason.TRANSITIVE_DEPENDENCY))
                .riskScore();
        double resource = stage.enrich(candidate("R", ImpactReason.RESOURCE_OR_CONFIG_CHANGE))
                .riskScore();

        // DIRECT: D = 1.0, I = 0.0 -> 0.35 + defaults.
        assertEquals(0.55, direct, 1e-12);
        // TRANSITIVE: I = 0.5 -> 0.125 + defaults.
        assertEquals(0.325, transitive, 1e-12);
        // RESOURCE: I = 1.0 -> 0.25 + defaults.
        assertEquals(0.45, resource, 1e-12);
        assertTrue(resource > transitive,
                "RESOURCE is more severe than TRANSITIVE in ImpactReason.severity, "
                        + "so it cannot carry a smaller indirect signal");
    }

    @Test
    void higherPriorityRanksFirst() {
        FakeTestHistorySource history = new FakeTestHistorySource()
                .withHistory(MODULE, "SlowClean", 4, 0, 5000.0, P)
                .withHistory(MODULE, "FastFailing", 4, 4, 1000.0, F);
        RiskEnrichmentStage stage = new RiskEnrichmentStage(history);

        List<RiskEnrichmentStage.Enrichment> ranked = stage.rank(
                List.of(candidate("SlowClean"), candidate("FastFailing")));

        assertEquals(List.of("FastFailing", "SlowClean"),
                ranked.stream().map(e -> e.identity().testClass()).toList());
    }

    @Test
    void flakyTestIsFlaggedAndDeprioritizedButKept() {
        FakeTestHistorySource history = new FakeTestHistorySource()
                .withHistory(MODULE, "Flaky", 4, 2, 100.0, P)
                .withExecutions(MODULE, "Flaky", P, F, P, F)
                .withHistory(MODULE, "Stable", 4, 0, 5000.0, P);
        RiskEnrichmentStage stage = new RiskEnrichmentStage(history);

        List<RiskEnrichmentStage.Enrichment> ranked = stage.rank(
                List.of(candidate("Flaky"), candidate("Stable")));

        RiskEnrichmentStage.Enrichment flaky = ranked.get(1);
        assertTrue(flaky.flaky());
        assertEquals("Flaky", flaky.identity().testClass());
        assertTrue(flaky.flakyReasons().stream()
                .anyMatch(reason -> reason.contains("alternating")));
        assertEquals("Stable", ranked.get(0).identity().testClass());
        assertEquals(2, ranked.size(), "a flaky test is deprioritized, never dropped");
    }

    @Test
    void equalPriorityIsBrokenByIdentity() {
        RiskEnrichmentStage stage = new RiskEnrichmentStage(TestHistorySource.empty());
        TestIdentity apiA = new TestIdentity("dspace-api", "A");
        TestIdentity webA = new TestIdentity("dspace-server-webapp", "A");
        ExecutionCandidate apiCandidate = new ExecutionCandidate(
                apiA.module(), apiA.testClass(), TestType.UNIT, ImpactReason.DIRECT_CHANGE, 10L);
        ExecutionCandidate webCandidate = new ExecutionCandidate(
                webA.module(), webA.testClass(), TestType.UNIT, ImpactReason.DIRECT_CHANGE, 10L);

        assertEquals(List.of(apiA, webA),
                stage.rank(List.of(webCandidate, apiCandidate)).stream()
                        .map(RiskEnrichmentStage.Enrichment::identity)
                        .toList());
    }

    @Test
    void rejectsNullCandidate() {
        RiskEnrichmentStage stage = new RiskEnrichmentStage(TestHistorySource.empty());

        assertThrows(NullPointerException.class, () -> stage.enrich(null));
        assertThrows(NullPointerException.class, () -> stage.rank(null));
    }
}
