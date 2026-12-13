package org.dspace.testgraph.scheduler;

import java.util.List;
import java.util.Objects;

/**
 * One unit of execution handed to a {@link TestRunner}.
 *
 * <p>{@code identities} is the full membership of the executed group, not just
 * its representative: commands are grouped per module and test type
 * (SPEC §4.4), so one command can cover several test classes and the report
 * cross-check must account for every one of them. {@code testType} selects the
 * report family ({@code surefire-reports} for unit tests,
 * {@code failsafe-reports} for integration tests) and {@code command} is the
 * Maven command that executes the group.</p>
 *
 * <p>{@link #identity()} returns the representative identity, the first one in
 * deterministic order, for code that needs a single identity.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record TestExecutionTask(
        List<TestIdentity> identities,
        TestType testType,
        List<String> command) {

    public TestExecutionTask {
        Objects.requireNonNull(identities, "identities must not be null");
        Objects.requireNonNull(testType, "testType must not be null");
        Objects.requireNonNull(command, "command must not be null");
        if (identities.isEmpty()) {
            throw new IllegalArgumentException("identities must not be empty");
        }
        for (TestIdentity identity : identities) {
            Objects.requireNonNull(identity, "identities must not contain null elements");
        }
        String module = identities.get(0).module();
        for (TestIdentity identity : identities) {
            if (!identity.module().equals(module)) {
                throw new IllegalArgumentException(
                        "all identities of a task must belong to the same module");
            }
        }
        identities = List.copyOf(identities);
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        for (String token : command) {
            if (token == null || token.isBlank()) {
                throw new IllegalArgumentException("command must not contain blank tokens");
            }
        }
        command = List.copyOf(command);
    }

    /** The representative identity: the first one in deterministic order. */
    public TestIdentity identity() {
        return identities.get(0);
    }

    /** The Maven module shared by every identity of the group. */
    public String module() {
        return identity().module();
    }
}
