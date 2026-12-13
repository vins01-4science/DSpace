package org.dspace.testgraph.scheduler;

import java.util.Set;

/**
 * Resolves the exclusive resources a {@link ModuleExecutionGroup} needs while it
 * runs.
 *
 * <p>The resolver is functional on purpose: production code can derive the set
 * from the module and test type (for example one database schema per module and
 * a fixed port per integration group), while tests can return a fixed set to
 * prove serialization. An empty set means the group needs no exclusive
 * resource and may run in parallel with anything else.</p>
 *
 * <p>{@link WaveExecutor} calls it on the worker thread that is about to run
 * the group, before the group starts, and passes the result to the injected
 * {@link ResourceLockManager}. The returned set must not be {@code null}.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
@FunctionalInterface
public interface ResourceResolver {

    /** Exclusive resources required by one group; empty when none. */
    Set<ResourceDescriptor> resolve(ModuleExecutionGroup group);

    /** Resolver for executions without exclusive resources. */
    static ResourceResolver none() {
        return group -> Set.of();
    }
}
