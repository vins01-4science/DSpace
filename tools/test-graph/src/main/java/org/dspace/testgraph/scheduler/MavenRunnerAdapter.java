package org.dspace.testgraph.scheduler;

import java.util.List;

/**
 * Translates a selection into the Maven command that executes it.
 *
 * <p>Phase 1 stays single-pass: one invocation per module and test type, with
 * the test filters derived from the plan (never the other way round).</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public class MavenRunnerAdapter {

    /**
     * Builds the Maven command for one module and test type.
     *
     * <p>The command deliberately omits {@code -am}: the two-phase reactor
     * contract installs the whole reactor first with
     * {@link #buildInstallCommand()}, then tests a single module. This keeps
     * the pinned single-pass command stable while making the pre-install
     * assumption explicit.</p>
     *
     * @param module      Maven module, e.g. {@code dspace-api}
     * @param testType    unit or integration tests
     * @param testClasses fully-qualified test classes to run
     * @return an immutable command list, empty when no test class is selected
     */
    public List<String> buildCommand(String module, TestType testType, List<String> testClasses) {
        if (module == null || module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        if (testType == null) {
            throw new IllegalArgumentException("testType must not be null");
        }
        if (testClasses == null) {
            throw new IllegalArgumentException("testClasses must not be null");
        }
        if (testClasses.isEmpty()) {
            return List.of();
        }
        for (String testClass : testClasses) {
            if (testClass == null || testClass.isBlank()) {
                throw new IllegalArgumentException("test class must not be blank");
            }
        }

        String csv = String.join(",", testClasses);
        return switch (testType) {
            case UNIT -> List.of(
                    "mvn",
                    "test",
                    "-pl",
                    module,
                    "-DskipUnitTests=false",
                    "-Dtest=" + csv,
                    "-Dsurefire.failIfNoSpecifiedTests=false");
            case INTEGRATION -> List.of(
                    "mvn",
                    "verify",
                    "-pl",
                    module,
                    "-DskipIntegrationTests=false",
                    "-Dit.test=" + csv,
                    "-Dfailsafe.failIfNoSpecifiedTests=false");
        };
    }

    /**
     * Builds the install phase of the two-phase reactor contract: install the
     * reactor (with the assembly profile) without running tests, so that
     * {@link #buildCommand} can then test a single module without {@code -am}.
     */
    public List<String> buildInstallCommand() {
        return List.of("mvn", "install", "-P-assembly", "-DskipTests");
    }
}
