package org.dspace.testgraph.scheduler;

/**
 * Coarse impact classification attached to every selected candidate.
 *
 * <p>Derived from {@link ImpactReason} so that a candidate can never carry a
 * category inconsistent with its reason.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public enum ImpactCategory {
    DIRECT,
    TRANSITIVE,
    RESOURCE
}
