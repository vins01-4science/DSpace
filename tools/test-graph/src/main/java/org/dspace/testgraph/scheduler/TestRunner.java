package org.dspace.testgraph.scheduler;

/**
 * Executes one {@link TestExecutionTask}. Implementations may start Maven;
 * tests inject a fake so no real Maven execution ever happens in the unit
 * suite.
 *
 * <p>The runner reports a verdict for the whole command. Throwing means the
 * command could not produce a verdict: the caller turns that into a
 * {@link ExecutionState#FAILED} result so the failure is never lost.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
@FunctionalInterface
public interface TestRunner {

    TestExecutionResult run(TestExecutionTask task) throws Exception;
}
