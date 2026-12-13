package org.dspace.testgraph.scheduler;

/**
 * Execution strategy of a plan.
 *
 * <p>{@link #SINGLE_PASS} is the Phase 1 strategy: one Maven invocation per
 * module and test type. {@link #SPECULATIVE} is reserved for the Phase 2
 * progressive scheduler.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public enum ExecutionStrategy {
    SINGLE_PASS,
    SPECULATIVE
}
