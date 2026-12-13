package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class TestExecutionTaskTest {

    private static final TestIdentity IDENTITY =
            new TestIdentity("dspace-api", "org.dspace.content.ItemServiceTest");
    private static final TestIdentity OTHER =
            new TestIdentity("dspace-api", "org.dspace.content.CollectionTest");

    private static TestExecutionTask task(List<TestIdentity> identities) {
        return new TestExecutionTask(identities, TestType.UNIT, List.of("mvn", "test"));
    }

    @Test
    void keepsFullGroupMembershipAndRepresentativeIdentity() {
        TestExecutionTask task = task(List.of(IDENTITY, OTHER));

        assertEquals(List.of(IDENTITY, OTHER), task.identities());
        assertEquals(IDENTITY, task.identity());
        assertEquals("dspace-api", task.module());
        assertEquals(TestType.UNIT, task.testType());
    }

    @Test
    void copiesIdentitiesDefensively() {
        List<TestIdentity> identities = new ArrayList<>(List.of(IDENTITY));
        TestExecutionTask task = task(identities);

        identities.add(OTHER);

        assertEquals(List.of(IDENTITY), task.identities());
        assertThrows(UnsupportedOperationException.class, () -> task.identities().add(OTHER));
    }

    @Test
    void copiesCommandDefensively() {
        List<String> command = new ArrayList<>(List.of("mvn", "test"));
        TestExecutionTask task = new TestExecutionTask(List.of(IDENTITY), TestType.UNIT, command);

        command.add("mutated");

        assertEquals(List.of("mvn", "test"), task.command());
        assertThrows(UnsupportedOperationException.class, () -> task.command().add("extra"));
    }

    @Test
    void rejectsNullAndEmptyGroupMembership() {
        assertThrows(NullPointerException.class,
                () -> new TestExecutionTask(null, TestType.UNIT, List.of("mvn", "test")));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionTask(List.of(), TestType.UNIT, List.of("mvn", "test")));
        assertThrows(NullPointerException.class,
                () -> new TestExecutionTask(Arrays.asList(IDENTITY, null), TestType.UNIT,
                        List.of("mvn", "test")));
    }

    @Test
    void rejectsIdentitiesFromDifferentModules() {
        TestIdentity otherModule =
                new TestIdentity("dspace-server-webapp", "org.dspace.app.rest.ItemIT");

        assertThrows(IllegalArgumentException.class,
                () -> task(List.of(IDENTITY, otherModule)));
    }

    @Test
    void rejectsNullTypeNullCommandAndEmptyCommand() {
        assertThrows(NullPointerException.class,
                () -> new TestExecutionTask(List.of(IDENTITY), null, List.of("mvn", "test")));
        assertThrows(NullPointerException.class,
                () -> new TestExecutionTask(List.of(IDENTITY), TestType.UNIT, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionTask(List.of(IDENTITY), TestType.UNIT, List.of()));
    }

    @Test
    void rejectsBlankCommandTokens() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionTask(List.of(IDENTITY), TestType.UNIT, List.of("mvn", " ")));
        assertThrows(IllegalArgumentException.class,
                () -> new TestExecutionTask(List.of(IDENTITY), TestType.UNIT,
                        Arrays.asList("mvn", null)));
    }
}
