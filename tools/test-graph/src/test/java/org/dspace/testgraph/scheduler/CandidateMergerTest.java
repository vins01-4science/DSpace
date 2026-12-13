package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class CandidateMergerTest {

    private final CandidateMerger merger = new CandidateMerger();

    private static ExecutionCandidate candidate(String module, String testClass, TestType testType) {
        return new ExecutionCandidate(module, testClass, testType, ImpactReason.DIRECT_CHANGE, 10L);
    }

    private static ExecutionState stateOf(
            List<ScheduledCandidate> candidates, String module, String testClass) {
        TestIdentity identity = new TestIdentity(module, testClass);
        return candidates.stream()
                .filter(candidate -> candidate.identity().equals(identity))
                .findFirst()
                .orElseThrow()
                .state();
    }

    @Test
    void mergeWavesDedupsByIdentityAndProducesPendingUnion() {
        ExecutionWave wave1 = new ExecutionWave(1, List.of(
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.authorize.AuthorizeServiceTest", TestType.UNIT)));
        ExecutionWave wave2 = new ExecutionWave(2, List.of(
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.INTEGRATION),
                candidate("dspace-server-webapp", "org.dspace.app.rest.ItemRestControllerIT", TestType.INTEGRATION)));

        List<ScheduledCandidate> merged = merger.mergeWaves(List.of(wave1, wave2));

        assertEquals(3, merged.size());
        assertTrue(merged.stream().allMatch(candidate -> candidate.state() == ExecutionState.PENDING));
        assertEquals(
                merged.size(),
                merged.stream().map(ScheduledCandidate::identity).distinct().count());
        assertEquals(merged, merger.mergeWaves(List.of(wave2, wave1)));
    }

    @Test
    void mergeKeepsExistingStatesAndLaterWavesOnlyAddPending() {
        ScheduledCandidate done = new ScheduledCandidate(
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                ExecutionState.DONE);
        ScheduledCandidate running = new ScheduledCandidate(
                candidate("dspace-api", "org.dspace.authorize.AuthorizeServiceTest", TestType.UNIT),
                ExecutionState.RUNNING);

        List<ScheduledCandidate> merged = merger.merge(
                List.of(done, running),
                List.of(new ExecutionWave(1, List.of(
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                        candidate("dspace-api", "org.dspace.authorize.AuthorizeServiceTest", TestType.UNIT),
                        candidate("dspace-server-webapp", "org.dspace.app.rest.ItemRestControllerIT", TestType.INTEGRATION)))));

        assertEquals(3, merged.size());
        assertEquals(ExecutionState.DONE, stateOf(
                merged, "dspace-api", "org.dspace.content.ItemServiceTest"));
        assertEquals(ExecutionState.RUNNING, stateOf(
                merged, "dspace-api", "org.dspace.authorize.AuthorizeServiceTest"));
        assertEquals(ExecutionState.PENDING, stateOf(
                merged, "dspace-server-webapp", "org.dspace.app.rest.ItemRestControllerIT"));
    }

    @Test
    void mergeNeverDowngradesFailedOrRunning() {
        assertEquals(ExecutionState.FAILED,
                CandidateMerger.mergeState(ExecutionState.FAILED, ExecutionState.PENDING));
        assertEquals(ExecutionState.FAILED,
                CandidateMerger.mergeState(ExecutionState.FAILED, ExecutionState.RUNNING));
        assertEquals(ExecutionState.FAILED,
                CandidateMerger.mergeState(ExecutionState.FAILED, ExecutionState.DONE));
        assertEquals(ExecutionState.RUNNING,
                CandidateMerger.mergeState(ExecutionState.RUNNING, ExecutionState.PENDING));
        assertEquals(ExecutionState.DONE,
                CandidateMerger.mergeState(ExecutionState.RUNNING, ExecutionState.DONE));
        assertEquals(ExecutionState.FAILED,
                CandidateMerger.mergeState(ExecutionState.RUNNING, ExecutionState.FAILED));
        assertEquals(ExecutionState.RUNNING,
                CandidateMerger.mergeState(ExecutionState.PENDING, ExecutionState.RUNNING));
    }

    @Test
    void scheduledCandidateTransitionsAreMonotonic() {
        ScheduledCandidate running = new ScheduledCandidate(
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                ExecutionState.RUNNING);

        assertEquals(ExecutionState.RUNNING, running.withState(ExecutionState.PENDING).state());
        assertEquals(ExecutionState.DONE, running.withState(ExecutionState.DONE).state());
        assertEquals(ExecutionState.FAILED, running.withState(ExecutionState.FAILED).state());
    }

    @Test
    void mergeCandidateMetadataIsDeterministicAcrossWavePermutations() {
        ExecutionCandidate first = new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.TRANSITIVE_DEPENDENCY, 5, 0.2d, Confidence.HIGH, 10L);
        ExecutionCandidate second = new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.INTEGRATION,
                ImpactReason.DIRECT_CHANGE, 3, 0.4d, Confidence.LOW, 20L);

        List<ScheduledCandidate> forward = merger.mergeWaves(List.of(
                new ExecutionWave(1, List.of(first)),
                new ExecutionWave(2, List.of(second))));
        List<ScheduledCandidate> backward = merger.mergeWaves(List.of(
                new ExecutionWave(1, List.of(second)),
                new ExecutionWave(2, List.of(first))));

        assertEquals(1, forward.size());
        assertEquals(forward, backward, "union metadata must not depend on wave permutation");

        ExecutionCandidate merged = forward.get(0).candidate();
        assertEquals(TestType.INTEGRATION, merged.testType(), "integration is the broader execution");
        assertEquals(ImpactReason.DIRECT_CHANGE, merged.impactReason(), "most severe impact reason wins");
        assertEquals(3, merged.priority(), "lower priority number wins");
        assertEquals(0.4d, merged.riskScore(), "highest risk score wins");
        assertEquals(Confidence.LOW, merged.confidence(), "least confident observation wins");
        assertEquals(20L, merged.estimatedDurationMs(), "longest duration wins");
    }

    @Test
    void mergeWavesRejectsNullInput() {
        assertThrows(IllegalArgumentException.class, () -> merger.mergeWaves(null));
        assertThrows(IllegalArgumentException.class, () -> merger.merge(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> merger.merge(List.of(), null));
    }
}
