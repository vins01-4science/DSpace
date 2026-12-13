package org.dspace.testgraph.scheduler;

/**
 * Coarse impact classification attached to every selected candidate.
 *
 * <p>Derived from {@link ImpactReason} so that a candidate can never carry a
 * category inconsistent with its reason.</p>
 */
public enum ImpactCategory {
    DIRECT,
    TRANSITIVE,
    RESOURCE
}
