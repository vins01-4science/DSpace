package org.dspace.testgraph.scheduler;

/**
 * Reason why the scheduler fell back to a broader or full test run.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public enum FallbackReason {
    NONE,
    GRAPH_UNAVAILABLE,
    GLOBAL_CONFIG_CHANGED
}
