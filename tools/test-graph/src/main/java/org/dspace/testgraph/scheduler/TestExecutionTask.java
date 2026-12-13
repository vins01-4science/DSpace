package org.dspace.testgraph.scheduler;

import java.util.List;
import java.util.Objects;

/**
 * One unit of execution handed to a {@link TestRunner}.
 *
 * <p>{@code identity} is the test identity the task was created for and
 * {@code command} is the Maven command that executes it. Commands are grouped
 * per module and test type (SPEC §4.4), so one command can cover several test
 * classes: the executor creates one task per group, using the group's first
 * candidate in deterministic order as the task identity, and projects the
 * verdict onto every identity of the group.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record TestExecutionTask(
        TestIdentity identity,
        List<String> command) {

    public TestExecutionTask {
        Objects.requireNonNull(identity, "identity must not be null");
        Objects.requireNonNull(command, "command must not be null");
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
}
