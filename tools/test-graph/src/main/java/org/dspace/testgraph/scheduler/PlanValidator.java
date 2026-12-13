package org.dspace.testgraph.scheduler;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates {@link ExecutionPlan} instances before serialization or execution.
 *
 * <p>Structural invariants (non-null plan fields, non-null waves and
 * candidates, non-blank candidate module/test class) are enforced by the record
 * constructors. This validator checks the plan-level rules that records cannot
 * express:</p>
 *
 * <ul>
 *   <li>supported schema version;</li>
 *   <li>non-blank commit and index version, the latter shaped as
 *       {@code sha256:<64 lowercase hex chars>} ({@link #INDEX_VERSION_PATTERN});</li>
 *   <li>non-blank runtime metadata when present;</li>
 *   <li>strictly increasing wave ids: waves are validated in list order and a
 *       later wave may never repeat or lower an earlier id (monotonic rule);</li>
 *   <li>unique candidate identity {@code (module, testClass)} across the whole
 *       plan, including across waves.</li>
 * </ul>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public class PlanValidator {

    /**
     * Accepted index version shape: a {@code sha256:} prefix followed by 64
     * lowercase hexadecimal characters (a content hash, not a label).
     */
    public static final Pattern INDEX_VERSION_PATTERN = Pattern.compile("sha256:[0-9a-f]{64}");

    public void validate(ExecutionPlan plan) {
        if (plan == null) {
            throw new IllegalArgumentException("ExecutionPlan must not be null");
        }
        if (!ExecutionPlan.SCHEMA_VERSION.equals(plan.schemaVersion())) {
            throw new IllegalArgumentException(
                    "Invalid or unsupported schemaVersion: " + plan.schemaVersion());
        }
        requireNonBlank(plan.commit(), "commit");
        requireNonBlank(plan.indexVersion(), "indexVersion");
        if (!INDEX_VERSION_PATTERN.matcher(plan.indexVersion()).matches()) {
            throw new IllegalArgumentException(
                    "indexVersion must match " + INDEX_VERSION_PATTERN.pattern()
                            + ": " + plan.indexVersion());
        }
        if (plan.planId() != null) {
            requireNonBlank(plan.planId(), "planId");
        }
        if (plan.baseSha() != null) {
            requireNonBlank(plan.baseSha(), "base");
        }
        if (plan.createdAt() != null) {
            requireNonBlank(plan.createdAt(), "createdAt");
        }

        Set<TestIdentity> seenCandidates = new HashSet<>();
        int previousWaveId = -1;
        for (ExecutionWave wave : plan.waves()) {
            if (wave.id() <= previousWaveId) {
                throw new IllegalArgumentException(
                        "Wave ids must be strictly increasing: " + previousWaveId
                                + " followed by " + wave.id());
            }
            previousWaveId = wave.id();

            for (ExecutionCandidate candidate : wave.candidates()) {
                if (!seenCandidates.add(candidate.identity())) {
                    throw new IllegalArgumentException(
                            "Duplicate candidate " + candidate.identity());
                }
            }
        }
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
