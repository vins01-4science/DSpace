package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ModuleExecutionGroup}: deterministic grouping and value
 * invariants.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class ModuleExecutionGroupTest {

    private static ExecutionCandidate candidate(String module, String testClass, TestType type) {
        return new ExecutionCandidate(module, testClass, type, ImpactReason.DIRECT_CHANGE, 10L);
    }

    @Test
    void groupsByModuleAndTypeInDeterministicOrder() {
        List<ModuleExecutionGroup> groups = ModuleExecutionGroup.groupAll(List.of(
                candidate("m2", "BTest", TestType.UNIT),
                candidate("m1", "ZIT", TestType.INTEGRATION),
                candidate("m1", "BTest", TestType.UNIT),
                candidate("m1", "ATest", TestType.UNIT)));

        assertEquals(
                List.of(
                        new ModuleExecutionGroup("m1", TestType.UNIT, List.of(
                                candidate("m1", "ATest", TestType.UNIT),
                                candidate("m1", "BTest", TestType.UNIT))),
                        new ModuleExecutionGroup("m1", TestType.INTEGRATION, List.of(
                                candidate("m1", "ZIT", TestType.INTEGRATION))),
                        new ModuleExecutionGroup("m2", TestType.UNIT, List.of(
                                candidate("m2", "BTest", TestType.UNIT)))),
                groups);
    }

    @Test
    void duplicateIdentityIsMergedBeforeGrouping() {
        List<ModuleExecutionGroup> groups = ModuleExecutionGroup.groupAll(List.of(
                candidate("m1", "ATest", TestType.UNIT),
                candidate("m1", "ATest", TestType.INTEGRATION)));

        assertEquals(1, groups.size());
        assertEquals(TestType.INTEGRATION, groups.get(0).testType());
        assertEquals(1, groups.get(0).candidates().size());
        assertEquals(List.of(new TestIdentity("m1", "ATest")), groups.get(0).identities());
    }

    @Test
    void groupingAnEmptySelectionProducesNoGroups() {
        assertEquals(List.of(), ModuleExecutionGroup.groupAll(List.of()));
    }

    @Test
    void rejectsCandidatesThatDoNotBelongToTheGroup() {
        assertThrows(IllegalArgumentException.class, () -> new ModuleExecutionGroup(
                "m1", TestType.UNIT, List.of(candidate("m2", "ATest", TestType.UNIT))));
        assertThrows(IllegalArgumentException.class, () -> new ModuleExecutionGroup(
                "m1", TestType.UNIT, List.of(candidate("m1", "ATest", TestType.INTEGRATION))));
    }

    @Test
    void rejectsMalformedGroups() {
        assertThrows(IllegalArgumentException.class, () -> new ModuleExecutionGroup(
                " ", TestType.UNIT, List.of(candidate("m1", "ATest", TestType.UNIT))));
        assertThrows(NullPointerException.class, () -> new ModuleExecutionGroup(
                "m1", null, List.of(candidate("m1", "ATest", TestType.UNIT))));
        assertThrows(IllegalArgumentException.class, () -> new ModuleExecutionGroup(
                "m1", TestType.UNIT, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new ModuleExecutionGroup(
                "m1", TestType.UNIT, List.of(
                        candidate("m1", "ATest", TestType.UNIT),
                        candidate("m1", "ATest", TestType.UNIT))));
    }

    @Test
    void candidateListIsImmutable() {
        ModuleExecutionGroup group = new ModuleExecutionGroup(
                "m1", TestType.UNIT, List.of(candidate("m1", "ATest", TestType.UNIT)));
        assertThrows(UnsupportedOperationException.class, () -> group.candidates().clear());
    }
}
