package org.dspace.testgraph.scheduler;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PlanValidatorTest {

    private static final String INDEX_VERSION =
            "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final PlanValidator validator = new PlanValidator();

    private static ExecutionPlan plan(List<ExecutionWave> waves) {
        return ExecutionPlan.of(
                "1.0",
                "abc123def",
                "base987",
                INDEX_VERSION,
                ExecutionStrategy.SINGLE_PASS,
                Confidence.HIGH,
                FallbackReason.NONE,
                waves);
    }

    private static ExecutionCandidate candidate(String module, String testClass, TestType type) {
        return new ExecutionCandidate(module, testClass, type, ImpactReason.DIRECT_CHANGE, 10L);
    }

    @Test
    void validateAcceptsValidPlan() {
        ExecutionPlan plan = plan(List.of(
                new ExecutionWave(1, WaveType.SINGLE_PASS, List.of(
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT)
                ))
        ));

        assertDoesNotThrow(() -> validator.validate(plan));
    }

    @Test
    void validateAcceptsEmptyWaveList() {
        assertDoesNotThrow(() -> validator.validate(plan(List.of())));
    }

    @Test
    void validateRejectsNullPlan() {
        assertThrows(IllegalArgumentException.class, () -> validator.validate(null));
    }

    @Test
    void validateRejectsBlankCommit() {
        ExecutionPlan blankCommit = ExecutionPlan.of(
                "1.0", "   ", "base987", INDEX_VERSION,
                ExecutionStrategy.SINGLE_PASS, Confidence.HIGH, FallbackReason.NONE, List.of());

        assertThrows(IllegalArgumentException.class, () -> validator.validate(blankCommit));
    }

    @Test
    void validateRejectsBlankIndexVersion() {
        ExecutionPlan blankIndex = ExecutionPlan.of(
                "1.0", "abc123def", "base987", "   ",
                ExecutionStrategy.SINGLE_PASS, Confidence.HIGH, FallbackReason.NONE, List.of());

        assertThrows(IllegalArgumentException.class, () -> validator.validate(blankIndex));
    }

    @Test
    void validateRejectsInvalidSchemaVersion() {
        ExecutionPlan blankVersion = ExecutionPlan.of(
                "", "abc123def", "base987", INDEX_VERSION,
                ExecutionStrategy.SINGLE_PASS, Confidence.HIGH, FallbackReason.NONE, List.of());
        ExecutionPlan unknownVersion = ExecutionPlan.of(
                "2.0", "abc123def", "base987", INDEX_VERSION,
                ExecutionStrategy.SINGLE_PASS, Confidence.HIGH, FallbackReason.NONE, List.of());

        assertThrows(IllegalArgumentException.class, () -> validator.validate(blankVersion));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(unknownVersion));
    }

    @Test
    void validateRejectsDuplicateIdentityAcrossWaves() {
        ExecutionPlan duplicateInSameWave = plan(List.of(
                new ExecutionWave(1, List.of(
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT)
                ))
        ));

        ExecutionPlan duplicateAcrossWaves = plan(List.of(
                new ExecutionWave(1, List.of(
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT)
                )),
                new ExecutionWave(2, List.of(
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT)
                ))
        ));

        assertThrows(IllegalArgumentException.class, () -> validator.validate(duplicateInSameWave));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(duplicateAcrossWaves));
    }

    @Test
    void validateRejectsSameTestClassEvenWithDifferentTestType() {
        ExecutionPlan plan = plan(List.of(
                new ExecutionWave(1, List.of(
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                        candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.INTEGRATION)
                ))
        ));

        assertThrows(IllegalArgumentException.class, () -> validator.validate(plan));
    }

    @Test
    void validateRejectsNonIncreasingWaveIds() {
        ExecutionPlan decreasing = plan(List.of(
                new ExecutionWave(2, List.of()),
                new ExecutionWave(1, List.of())
        ));
        ExecutionPlan repeated = plan(List.of(
                new ExecutionWave(1, List.of()),
                new ExecutionWave(1, List.of())
        ));

        assertThrows(IllegalArgumentException.class, () -> validator.validate(decreasing));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(repeated));
    }

    @Test
    void validateRejectsMalformedIndexVersion() {
        ExecutionPlan notAHash = ExecutionPlan.of(
                "1.0", "abc123def", "base987", "banana",
                ExecutionStrategy.SINGLE_PASS, Confidence.HIGH, FallbackReason.NONE, List.of());
        ExecutionPlan truncated = ExecutionPlan.of(
                "1.0", "abc123def", "base987", "sha256:deadbeef",
                ExecutionStrategy.SINGLE_PASS, Confidence.HIGH, FallbackReason.NONE, List.of());
        ExecutionPlan nonHex = ExecutionPlan.of(
                "1.0", "abc123def", "base987",
                "sha256:zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz",
                ExecutionStrategy.SINGLE_PASS, Confidence.HIGH, FallbackReason.NONE, List.of());

        assertThrows(IllegalArgumentException.class, () -> validator.validate(notAHash));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(truncated));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(nonHex));
    }
}
