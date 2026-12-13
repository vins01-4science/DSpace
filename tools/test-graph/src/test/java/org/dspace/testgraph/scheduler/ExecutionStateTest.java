package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionStateTest {

    @Test
    void terminalStatesAreDoneFailedAndSkipped() {
        assertFalse(ExecutionState.PENDING.isTerminal());
        assertFalse(ExecutionState.RUNNING.isTerminal());
        assertTrue(ExecutionState.DONE.isTerminal());
        assertTrue(ExecutionState.FAILED.isTerminal());
        assertTrue(ExecutionState.SKIPPED.isTerminal());
    }

    @Test
    void mergeUsesTotalPrecedenceFailedSkippedDoneRunningPending() {
        List<ExecutionState> ascending = List.of(
                ExecutionState.PENDING,
                ExecutionState.RUNNING,
                ExecutionState.DONE,
                ExecutionState.SKIPPED,
                ExecutionState.FAILED);

        for (int i = 0; i < ascending.size(); i++) {
            for (int j = 0; j < ascending.size(); j++) {
                ExecutionState lower = ascending.get(i);
                ExecutionState higher = ascending.get(j);
                ExecutionState expected = ascending.get(Math.max(i, j));

                assertEquals(expected, lower.merge(higher),
                        () -> lower + ".merge(" + higher + ")");
                assertEquals(expected, higher.merge(lower),
                        () -> higher + ".merge(" + lower + ")");
            }
        }
    }

    @Test
    void failedIsNeverLostAfterDone() {
        assertEquals(ExecutionState.FAILED, ExecutionState.DONE.merge(ExecutionState.FAILED));
        assertEquals(ExecutionState.FAILED, ExecutionState.FAILED.merge(ExecutionState.DONE));
    }

    @Test
    void runningIsNeverDowngradedToPending() {
        assertEquals(ExecutionState.RUNNING, ExecutionState.RUNNING.merge(ExecutionState.PENDING));
        assertEquals(ExecutionState.PENDING, ExecutionState.PENDING.merge(ExecutionState.PENDING));
    }

    @Test
    void rejectsNullIncomingState() {
        assertThrows(IllegalArgumentException.class, () -> ExecutionState.PENDING.merge(null));
    }
}
