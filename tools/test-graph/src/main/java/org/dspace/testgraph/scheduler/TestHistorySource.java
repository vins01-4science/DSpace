package org.dspace.testgraph.scheduler;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Read-only history view consumed by {@link RiskEnrichmentStage}.
 *
 * <p>Aggregates and raw executions are separate calls on purpose:
 * {@link TestHistory} feeds the risk score and the duration, while
 * {@link FlakyTestAnalyzer} needs the ordered pass/fail sequence of
 * {@link TestExecution}s. Implementations must be deterministic for a fixed
 * store and must treat unknown identities as empty, never as an error.
 * {@link TestHistoryRepository} is the persistent implementation; tests use
 * in-memory fakes.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public interface TestHistorySource {

    /** Aggregated history of one test, or empty when it has none. */
    Optional<TestHistory> history(TestIdentity identity);

    /** All stored executions of one test, oldest first. */
    List<TestExecution> executions(TestIdentity identity);

    /** A source with no history at all: every test uses conservative defaults. */
    static TestHistorySource empty() {
        return new TestHistorySource() {
            @Override
            public Optional<TestHistory> history(TestIdentity identity) {
                Objects.requireNonNull(identity, "identity must not be null");
                return Optional.empty();
            }

            @Override
            public List<TestExecution> executions(TestIdentity identity) {
                Objects.requireNonNull(identity, "identity must not be null");
                return List.of();
            }
        };
    }
}
