package org.dspace.testgraph.scheduler;

/**
 * Purpose of a wave inside an execution plan.
 *
 * <p>Phase 1 only produces {@link #SINGLE_PASS}. The remaining values describe
 * the progressive waves of the Phase 2 scheduler (SPEC §4.4).</p>
 */
public enum WaveType {
    SINGLE_PASS,
    DIRECT_IMPACT,
    TRANSITIVE_IMPACT,
    RISK_ENRICHMENT
}
