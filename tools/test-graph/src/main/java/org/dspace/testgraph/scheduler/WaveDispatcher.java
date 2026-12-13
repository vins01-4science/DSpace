package org.dspace.testgraph.scheduler;

import java.util.List;

/**
 * Dispatches one group of candidates that share a module and test type.
 *
 * <p>The scheduler depends on this small seam instead of
 * {@link WaveExecutor} directly, so it can be exercised with a fake dispatcher
 * (no Maven execution) and an injected dispatcher that returns incomplete
 * results.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
@FunctionalInterface
public interface WaveDispatcher {

    List<TestExecutionResult> dispatch(List<ExecutionCandidate> candidates);
}
