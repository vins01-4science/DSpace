package org.dspace.testgraph.scheduler;

import java.util.Comparator;
import java.util.Objects;

/**
 * A candidate together with its current {@link ExecutionState}.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record ScheduledCandidate(
        ExecutionCandidate candidate,
        ExecutionState state) {

    public static final Comparator<ScheduledCandidate> DETERMINISTIC_ORDER =
            Comparator.comparing(ScheduledCandidate::identity);

    public ScheduledCandidate {
        Objects.requireNonNull(candidate, "candidate must not be null");
        Objects.requireNonNull(state, "state must not be null");
    }

    public TestIdentity identity() {
        return candidate.identity();
    }

    /**
     * Applies a state observation without ever downgrading the current state.
     */
    public ScheduledCandidate withState(ExecutionState newState) {
        return new ScheduledCandidate(candidate, state.merge(newState));
    }
}
