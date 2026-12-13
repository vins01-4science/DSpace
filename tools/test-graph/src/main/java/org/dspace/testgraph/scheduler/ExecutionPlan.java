package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic execution plan produced by the test-graph scheduler.
 *
 * <p>The model follows SPEC §7. {@code planId} and {@code createdAt} are
 * runtime metadata: they are excluded from canonical JSON and from
 * {@link #equals(Object)} so that two plans generated from identical inputs and
 * index compare equal.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record ExecutionPlan(
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String planId,
        String schemaVersion,
        String commit,
        String baseSha,
        String indexVersion,
        ExecutionStrategy strategy,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String createdAt,
        Confidence confidence,
        FallbackReason fallbackReason,
        List<ExecutionWave> waves) {

    public static final String SCHEMA_VERSION = "1.0";

    public ExecutionPlan {
        Objects.requireNonNull(schemaVersion, "schemaVersion must not be null");
        Objects.requireNonNull(commit, "commit must not be null");
        Objects.requireNonNull(indexVersion, "indexVersion must not be null");
        Objects.requireNonNull(strategy, "strategy must not be null");
        Objects.requireNonNull(confidence, "confidence must not be null");
        Objects.requireNonNull(waves, "waves must not be null");
        if (waves.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("waves must not contain null elements");
        }
        waves = List.copyOf(waves);
    }

    /**
     * Builds a plan without runtime metadata.
     */
    public static ExecutionPlan of(
            String schemaVersion,
            String commit,
            String baseSha,
            String indexVersion,
            ExecutionStrategy strategy,
            Confidence confidence,
            FallbackReason fallbackReason,
            List<ExecutionWave> waves) {
        return new ExecutionPlan(
                null, schemaVersion, commit, baseSha, indexVersion, strategy, null,
                confidence, fallbackReason, waves);
    }

    /**
     * Empty plan template. It is intentionally not valid until commit and index
     * version are filled in; {@link PlanValidator} rejects it.
     */
    public static ExecutionPlan empty() {
        return of(
                SCHEMA_VERSION,
                "",
                null,
                "",
                ExecutionStrategy.SINGLE_PASS,
                Confidence.LOW,
                FallbackReason.NONE,
                List.of());
    }

    /**
     * Returns a copy carrying runtime metadata.
     */
    public ExecutionPlan withRuntimeMetadata(String planId, String createdAt) {
        return new ExecutionPlan(
                planId, schemaVersion, commit, baseSha, indexVersion, strategy, createdAt,
                confidence, fallbackReason, waves);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ExecutionPlan that)) {
            return false;
        }
        return Objects.equals(schemaVersion, that.schemaVersion)
                && Objects.equals(commit, that.commit)
                && Objects.equals(baseSha, that.baseSha)
                && Objects.equals(indexVersion, that.indexVersion)
                && strategy == that.strategy
                && confidence == that.confidence
                && fallbackReason == that.fallbackReason
                && Objects.equals(waves, that.waves);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                schemaVersion,
                commit,
                baseSha,
                indexVersion,
                strategy,
                confidence,
                fallbackReason,
                waves);
    }
}
