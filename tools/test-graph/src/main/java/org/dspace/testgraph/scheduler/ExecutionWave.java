package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

/**
 * A wave of test candidates that can be executed together.
 *
 * <p>Candidates are kept sorted by {@link ExecutionCandidate#DETERMINISTIC_ORDER}
 * and the list is immutable. Wave ids are ordered by {@link PlanValidator}.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record ExecutionWave(
        int id,
        WaveType type,
        @JsonProperty("tests") List<ExecutionCandidate> candidates) {

    /**
     * Convenience constructor for a Phase 1 single-pass wave.
     */
    public ExecutionWave(int id, List<ExecutionCandidate> candidates) {
        this(id, WaveType.SINGLE_PASS, candidates);
    }

    public ExecutionWave {
        if (id < 0) {
            throw new IllegalArgumentException("wave id must be >= 0");
        }
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(candidates, "candidates must not be null");
        if (candidates.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("candidates must not contain null elements");
        }
        candidates = candidates.stream()
                .sorted(ExecutionCandidate.DETERMINISTIC_ORDER)
                .toList();
    }
}
