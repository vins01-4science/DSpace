package org.dspace.testgraph.scheduler;

/**
 * Classification of a test class for execution scheduling.
 *
 * <p>{@link #UNIT} maps to Surefire in the Maven {@code test} phase,
 * {@link #INTEGRATION} maps to Failsafe in the {@code verify} phase. A test
 * class is identified by {@code (module, FQCN)}; the type is an execution
 * attribute, so the same identity must not appear twice with different types.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public enum TestType {
    UNIT,
    INTEGRATION
}
