package org.dspace.testgraph.scheduler;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MavenRunnerAdapterTest {

    private final MavenRunnerAdapter adapter = new MavenRunnerAdapter();

    @Test
    void buildsSinglePassUnitTestCommand() {
        List<String> command = adapter.buildCommand(
                "dspace-api",
                TestType.UNIT,
                List.of("org.dspace.core.ContextTest", "org.dspace.content.ItemServiceTest")
        );

        assertEquals(
                List.of(
                        "mvn",
                        "test",
                        "-pl",
                        "dspace-api",
                        "-DskipUnitTests=false",
                        "-Dtest=org.dspace.core.ContextTest,org.dspace.content.ItemServiceTest",
                        "-Dsurefire.failIfNoSpecifiedTests=false"
                ),
                command
        );
    }

    @Test
    void buildsSinglePassIntegrationTestCommand() {
        List<String> command = adapter.buildCommand(
                "dspace-server-webapp",
                TestType.INTEGRATION,
                List.of("org.dspace.app.rest.ItemRestControllerIT")
        );

        assertEquals(
                List.of(
                        "mvn",
                        "verify",
                        "-pl",
                        "dspace-server-webapp",
                        "-DskipIntegrationTests=false",
                        "-Dit.test=org.dspace.app.rest.ItemRestControllerIT",
                        "-Dfailsafe.failIfNoSpecifiedTests=false"
                ),
                command
        );
    }

    @Test
    void returnsEmptyCommandListWhenSelectionIsEmpty() {
        List<String> unitCommand = adapter.buildCommand(
                "dspace-api",
                TestType.UNIT,
                List.of()
        );
        List<String> integrationCommand = adapter.buildCommand(
                "dspace-api",
                TestType.INTEGRATION,
                List.of()
        );

        assertTrue(unitCommand.isEmpty());
        assertTrue(integrationCommand.isEmpty());
    }

    @Test
    void buildsSeparateUnitAndIntegrationCommandsForSameModule() {
        List<String> unitCommand = adapter.buildCommand(
                "dspace-api",
                TestType.UNIT,
                List.of("org.dspace.core.ContextTest")
        );
        List<String> integrationCommand = adapter.buildCommand(
                "dspace-api",
                TestType.INTEGRATION,
                List.of("org.dspace.core.ContextIT")
        );

        assertEquals("test", unitCommand.get(1));
        assertEquals("-Dtest=org.dspace.core.ContextTest", unitCommand.get(5));
        assertEquals("verify", integrationCommand.get(1));
        assertEquals("-Dit.test=org.dspace.core.ContextIT", integrationCommand.get(5));
    }

    @Test
    void buildsTwoPhaseInstallCommand() {
        List<String> command = adapter.buildInstallCommand();

        assertEquals(List.of("mvn", "install", "-P-assembly", "-DskipTests"), command);
        assertThrows(UnsupportedOperationException.class, () -> command.add("extra"));
    }

    @Test
    void rejectsBlankModule() {
        assertThrows(IllegalArgumentException.class, () -> adapter.buildCommand(
                "   ",
                TestType.UNIT,
                List.of("org.dspace.core.ContextTest")
        ));
    }

    @Test
    void rejectsNullArguments() {
        assertThrows(IllegalArgumentException.class, () -> adapter.buildCommand(
                null,
                TestType.UNIT,
                List.of("org.dspace.core.ContextTest")
        ));
        assertThrows(IllegalArgumentException.class, () -> adapter.buildCommand(
                "dspace-api",
                null,
                List.of("org.dspace.core.ContextTest")
        ));
        assertThrows(IllegalArgumentException.class, () -> adapter.buildCommand(
                "dspace-api",
                TestType.UNIT,
                null
        ));
    }

    @Test
    void returnsImmutableCommandList() {
        List<String> command = adapter.buildCommand(
                "dspace-api",
                TestType.UNIT,
                List.of("org.dspace.core.ContextTest")
        );

        assertThrows(UnsupportedOperationException.class, () -> command.add("extra"));
    }
}
