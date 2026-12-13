package org.dspace.testgraph.scheduler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Merges execution waves into one deterministic candidate list.
 *
 * <p>The merge is a monotonic union keyed by {@link TestIdentity}: duplicates
 * are collapsed, metadata is merged conservatively (see
 * {@link ExecutionCandidate#mergeMetadata(ExecutionCandidate)}), an already
 * observed state is never downgraded (see {@link ExecutionState#merge}), and
 * candidates first seen in a later wave are only ever added as
 * {@link ExecutionState#PENDING}.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class CandidateMerger {

    /**
     * Merges waves into a pending union, deduplicated by identity.
     */
    public List<ScheduledCandidate> mergeWaves(List<ExecutionWave> waves) {
        if (waves == null) {
            throw new IllegalArgumentException("waves must not be null");
        }
        return merge(List.of(), waves);
    }

    /**
     * Merges waves into an existing snapshot without downgrading known states.
     */
    public List<ScheduledCandidate> merge(
            List<ScheduledCandidate> existing, List<ExecutionWave> waves) {
        if (existing == null) {
            throw new IllegalArgumentException("existing must not be null");
        }
        if (waves == null) {
            throw new IllegalArgumentException("waves must not be null");
        }

        Map<TestIdentity, ScheduledCandidate> merged = new HashMap<>();
        for (ScheduledCandidate candidate : existing) {
            if (candidate == null) {
                throw new IllegalArgumentException("existing must not contain null elements");
            }
            merged.merge(
                    candidate.identity(),
                    candidate,
                    (current, incoming) -> new ScheduledCandidate(
                            current.candidate().mergeMetadata(incoming.candidate()),
                            mergeState(current.state(), incoming.state())));
        }

        for (ExecutionWave wave : waves) {
            if (wave == null) {
                throw new IllegalArgumentException("waves must not contain null elements");
            }
            for (ExecutionCandidate candidate : wave.candidates()) {
                merged.merge(
                        candidate.identity(),
                        new ScheduledCandidate(candidate, ExecutionState.PENDING),
                        (current, incoming) -> new ScheduledCandidate(
                                current.candidate().mergeMetadata(incoming.candidate()),
                                current.state()));
            }
        }

        return merged.values().stream()
                .sorted(ScheduledCandidate.DETERMINISTIC_ORDER)
                .toList();
    }

    /**
     * Monotonic merge of two observed states.
     */
    public static ExecutionState mergeState(ExecutionState existing, ExecutionState incoming) {
        if (existing == null) {
            throw new IllegalArgumentException("existing state must not be null");
        }
        if (incoming == null) {
            throw new IllegalArgumentException("incoming state must not be null");
        }
        return existing.merge(incoming);
    }
}
