package org.dspace.testgraph.scheduler;

import java.util.List;
import java.util.Objects;

/**
 * Computes execution priority (SPEC §5.3, PLAN M3).
 *
 * <p>The normative formula is
 * {@code Priority(t) = Risk(t) / max(Duration_t, min_duration_ms)}: a test is
 * more urgent when its {@link RiskScorer risk} is higher and less urgent when
 * it is slow. Risk is the normalized score in {@code [0, 1]} produced by the
 * risk model; duration is the rolling average from {@link TestHistory} or any
 * other estimate. The duration floor defaults to
 * {@value #DEFAULT_MIN_DURATION_MS} ms, so missing history (or a zero
 * duration) yields a finite priority instead of a division by zero or
 * {@code NaN}. Risk is clamped into {@code [0, 1]}; NaN is rejected. Higher
 * priority sorts first.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class PriorityCalculator {

    /** Conservative non-zero duration used when history has no duration. */
    public static final long DEFAULT_MIN_DURATION_MS = 1000L;

    private final long minDurationMs;

    public PriorityCalculator() {
        this(DEFAULT_MIN_DURATION_MS);
    }

    public PriorityCalculator(long minDurationMs) {
        if (minDurationMs < 1) {
            throw new IllegalArgumentException("minDurationMs must be >= 1");
        }
        this.minDurationMs = minDurationMs;
    }

    public long minDurationMs() {
        return minDurationMs;
    }

    /** Priority value only, useful for comparisons and tests. */
    public double score(double risk, long durationMs) {
        return priority(clamp01("risk", risk), durationMs);
    }

    /** Priority with its inputs, for explainable rankings. */
    public PriorityScore score(TestIdentity identity, double risk, long durationMs) {
        Objects.requireNonNull(identity, "identity must not be null");
        double normalizedRisk = clamp01("risk", risk);
        return new PriorityScore(
                identity,
                normalizedRisk,
                durationMs,
                priority(normalizedRisk, durationMs));
    }

    /** Sorts scores highest priority first; the input is left untouched. */
    public List<PriorityScore> rank(List<PriorityScore> scores) {
        Objects.requireNonNull(scores, "scores must not be null");
        return scores.stream().sorted().toList();
    }

    private double priority(double risk, long durationMs) {
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0");
        }
        return risk / Math.max(durationMs, minDurationMs);
    }

    private static double clamp01(String name, double value) {
        if (Double.isNaN(value)) {
            throw new IllegalArgumentException(name + " must not be NaN");
        }
        return Math.max(0.0, Math.min(1.0, value));
    }
}
