package org.dspace.testgraph.scheduler;

/**
 * Reason why a test candidate was selected as impacted.
 *
 * <p>{@link #DIRECT_CLASS_CHANGE} and {@link #DIRECT_CHANGE} are both kept: the
 * former names a class-level edge, the latter is the category-level reason used
 * by the plan fixtures. Both map to {@link ImpactCategory#DIRECT}.</p>
 *
 * <p>{@link #severity()} orders reasons from least to most conservative and is
 * used when duplicate candidates are merged.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public enum ImpactReason {
    DIRECT_CLASS_CHANGE(ImpactCategory.DIRECT, 3),
    DIRECT_CHANGE(ImpactCategory.DIRECT, 2),
    TRANSITIVE_DEPENDENCY(ImpactCategory.TRANSITIVE, 0),
    RESOURCE_OR_CONFIG_CHANGE(ImpactCategory.RESOURCE, 1);

    private final ImpactCategory category;
    private final int severity;

    ImpactReason(ImpactCategory category, int severity) {
        this.category = category;
        this.severity = severity;
    }

    public ImpactCategory category() {
        return category;
    }

    public int severity() {
        return severity;
    }
}
