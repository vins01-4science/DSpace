package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Comparator;
import java.util.Objects;

/**
 * A single test class scheduled for execution.
 *
 * <p>{@code priority}, {@code riskScore} and {@code confidence} are optional
 * metadata. Phase 1 carries them but makes no ordering claim based on them
 * (SPEC §4.4); {@link #DETERMINISTIC_ORDER} uses them only as tie-breakers so
 * that the sort is total and {@code compare == 0} implies {@link #equals(Object)}.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record ExecutionCandidate(
        String module,
        String testClass,
        TestType testType,
        ImpactReason impactReason,
        Integer priority,
        Double riskScore,
        Confidence confidence,
        Long estimatedDurationMs) {

    /**
     * Total sort key: primary order is
     * {@code (module, testType, impactCategory, testClass)} as required by
     * SPEC §4.4; the remaining fields are deterministic tie-breakers only.
     */
    public static final Comparator<ExecutionCandidate> DETERMINISTIC_ORDER =
            Comparator.comparing(ExecutionCandidate::module)
                    .thenComparing(ExecutionCandidate::testType)
                    .thenComparing(ExecutionCandidate::impactCategory)
                    .thenComparing(ExecutionCandidate::testClass)
                    .thenComparing(ExecutionCandidate::impactReason)
                    .thenComparing(
                            ExecutionCandidate::priority,
                            Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(
                            ExecutionCandidate::riskScore,
                            Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(ExecutionCandidate::confidence)
                    .thenComparing(
                            ExecutionCandidate::estimatedDurationMs,
                            Comparator.nullsLast(Comparator.naturalOrder()));

    /**
     * Convenience constructor for the Phase 1 case where only the selection
     * facts are known.
     */
    public ExecutionCandidate(
            String module,
            String testClass,
            TestType testType,
            ImpactReason impactReason,
            long estimatedDurationMs) {
        this(module, testClass, testType, impactReason, null, null, Confidence.MEDIUM, estimatedDurationMs);
    }

    public ExecutionCandidate {
        Objects.requireNonNull(module, "module must not be null");
        Objects.requireNonNull(testClass, "testClass must not be null");
        Objects.requireNonNull(testType, "testType must not be null");
        Objects.requireNonNull(impactReason, "impactReason must not be null");
        Objects.requireNonNull(confidence, "confidence must not be null");
        if (module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        if (testClass.isBlank()) {
            throw new IllegalArgumentException("testClass must not be blank");
        }
        if (priority != null && priority < 0) {
            throw new IllegalArgumentException("priority must be >= 0 when present");
        }
        if (riskScore != null && (!Double.isFinite(riskScore) || riskScore < 0)) {
            throw new IllegalArgumentException("riskScore must be finite and >= 0 when present");
        }
        if (estimatedDurationMs != null && estimatedDurationMs < 0) {
            throw new IllegalArgumentException("estimatedDurationMs must be >= 0 when present");
        }
    }

    @JsonProperty(value = "impactCategory", access = JsonProperty.Access.READ_ONLY)
    public ImpactCategory impactCategory() {
        return impactReason.category();
    }

    public TestIdentity identity() {
        return new TestIdentity(module, testClass);
    }

    /**
     * Merges metadata of another observation of the same identity.
     *
     * <p>The merge is conservative, commutative, associative and idempotent, so
     * the result does not depend on the order in which waves are visited:
     * integration wins over unit (broader execution), the most severe impact
     * reason wins, the lowest priority number, the highest risk score, the
     * least confident observation and the longest duration are kept.</p>
     *
     * @param other another candidate with the same {@link #identity()}
     * @return merged candidate
     * @throws IllegalArgumentException when the identities differ
     */
    public ExecutionCandidate mergeMetadata(ExecutionCandidate other) {
        Objects.requireNonNull(other, "other must not be null");
        if (!identity().equals(other.identity())) {
            throw new IllegalArgumentException(
                    "Cannot merge candidates with different identities: "
                            + identity() + " and " + other.identity());
        }
        return new ExecutionCandidate(
                module,
                testClass,
                testType.compareTo(other.testType) >= 0 ? testType : other.testType,
                mostSevere(impactReason, other.impactReason),
                minNullable(priority, other.priority),
                maxNullable(riskScore, other.riskScore),
                confidence.ordinal() >= other.confidence.ordinal() ? confidence : other.confidence,
                maxNullable(estimatedDurationMs, other.estimatedDurationMs));
    }

    private static ImpactReason mostSevere(ImpactReason left, ImpactReason right) {
        if (left.severity() != right.severity()) {
            return left.severity() > right.severity() ? left : right;
        }
        return left.name().compareTo(right.name()) <= 0 ? left : right;
    }

    private static Integer minNullable(Integer left, Integer right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return Math.min(left, right);
    }

    private static Double maxNullable(Double left, Double right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return Math.max(left, right);
    }

    private static Long maxNullable(Long left, Long right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return Math.max(left, right);
    }
}
