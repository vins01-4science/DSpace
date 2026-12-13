package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionPlanTest {

    @Test
    void createsEmptyExecutionPlan() {
        ExecutionPlan plan = ExecutionPlan.empty();

        assertNotNull(plan);
        assertEquals("1.0", plan.schemaVersion());
        assertEquals(ExecutionStrategy.SINGLE_PASS, plan.strategy());
        assertEquals(FallbackReason.NONE, plan.fallbackReason());
        assertEquals(List.of(), plan.waves());
    }
}
