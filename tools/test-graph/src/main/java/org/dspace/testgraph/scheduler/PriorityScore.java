package org.dspace.testgraph.scheduler;

import java.util.Objects;

/**
 * Priority of one test (SPEC §5.3): {@code P(failure) * impact / duration}.
 *
 * <p>Higher priority means "run earlier". Natural order is highest priority
 * first, ties broken by {@link TestIdentity} so ordering is deterministic.
 * The recorded {@code priority} is the value used for ordering; the inputs are
 * kept so a ranking can be explained.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record PriorityScore(
        TestIdentity identity,
        double failureProbability,
        double impact,
        long durationMs,
        double priority) implements Comparable<PriorityScore> {

    public PriorityScore {
        Objects.requireNonNull(identity, "identity must not be null");
        requireUnitRange("failureProbability", failureProbability);
        requireUnitRange("impact", impact);
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0");
        }
        if (!Double.isFinite(priority) || priority < 0) {
            throw new IllegalArgumentException("priority must be finite and >= 0");
        }
    }

    private static void requireUnitRange(String name, double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException(name + " must be within [0, 1]");
        }
    }

    /** Highest priority first, then identity ascending for a total order. */
    @Override
    public int compareTo(PriorityScore other) {
        int byPriority = Double.compare(other.priority, priority);
        return byPriority != 0 ? byPriority : identity.compareTo(other.identity);
    }
}
