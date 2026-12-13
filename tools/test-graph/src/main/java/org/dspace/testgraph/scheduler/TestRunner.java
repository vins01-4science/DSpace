package org.dspace.testgraph.scheduler;

import java.util.List;

/**
 * Executes one {@link TestExecutionTask}. Implementations may start Maven;
 * tests inject a fake so no real Maven execution ever happens in the unit
 * suite.
 *
 * <p>The runner returns one terminal verdict per identity selected by the
 * task, in any order. A group command can cover several test classes, so a
 * single verdict for the whole command is not enough: every selected identity
 * must be accounted for. Throwing means the command could not produce a
 * verdict: the caller turns that into a {@link ExecutionState#FAILED} result
 * for every identity of the group so the failure is never lost.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
@FunctionalInterface
public interface TestRunner {

    List<TestExecutionResult> run(TestExecutionTask task) throws Exception;
}
