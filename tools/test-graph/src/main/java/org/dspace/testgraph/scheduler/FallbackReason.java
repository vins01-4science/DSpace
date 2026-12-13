package org.dspace.testgraph.scheduler;

/**
 * Reason why the scheduler fell back to a broader or full test run.
 */
public enum FallbackReason {
    NONE,
    GRAPH_UNAVAILABLE,
    GLOBAL_CONFIG_CHANGED
}
