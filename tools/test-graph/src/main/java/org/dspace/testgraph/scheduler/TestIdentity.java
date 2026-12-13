package org.dspace.testgraph.scheduler;

import java.util.Comparator;
import java.util.Objects;

/**
 * Identity of a scheduled test.
 *
 * <p>Identity is the pair {@code (module, testClass)} per SPEC §4.6: simple
 * class names are not unique across modules and must not be used as plan keys.
 * The test type is an execution attribute of {@link ExecutionCandidate}, not
 * part of identity.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record TestIdentity(
        String module,
        String testClass) implements Comparable<TestIdentity> {

    public static final Comparator<TestIdentity> DETERMINISTIC_ORDER =
            Comparator.comparing(TestIdentity::module)
                    .thenComparing(TestIdentity::testClass);

    public TestIdentity {
        Objects.requireNonNull(module, "module must not be null");
        Objects.requireNonNull(testClass, "testClass must not be null");
        if (module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        if (testClass.isBlank()) {
            throw new IllegalArgumentException("testClass must not be blank");
        }
    }

    public static TestIdentity of(ExecutionCandidate candidate) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        return new TestIdentity(candidate.module(), candidate.testClass());
    }

    @Override
    public int compareTo(TestIdentity other) {
        return DETERMINISTIC_ORDER.compare(this, other);
    }
}
