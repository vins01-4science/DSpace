package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TestExecutionTaskTest {

    private static final TestIdentity IDENTITY =
            new TestIdentity("dspace-api", "org.dspace.content.ItemServiceTest");

    @Test
    void keepsIdentityAndCommand() {
        TestExecutionTask task = new TestExecutionTask(IDENTITY, List.of("mvn", "test"));

        assertEquals(IDENTITY, task.identity());
        assertEquals(List.of("mvn", "test"), task.command());
    }

    @Test
    void copiesCommandDefensively() {
        List<String> command = new ArrayList<>(List.of("mvn", "test"));
        TestExecutionTask task = new TestExecutionTask(IDENTITY, command);

        command.add("mutated");

        assertEquals(List.of("mvn", "test"), task.command());
        assertThrows(UnsupportedOperationException.class, () -> task.command().add("extra"));
    }

    @Test
    void rejectsNullIdentityNullCommandAndEmptyCommand() {
        assertThrows(NullPointerException.class,
                () -> new TestExecutionTask(null, List.of("mvn", "test")));
        assertThrows(NullPointerException.class,
                () -> new TestExecutionTask(IDENTITY, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionTask(IDENTITY, List.of()));
    }

    @Test
    void rejectsBlankCommandTokens() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionTask(IDENTITY, List.of("mvn", " ")));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionTask(IDENTITY, java.util.Arrays.asList("mvn", null)));
    }
}
