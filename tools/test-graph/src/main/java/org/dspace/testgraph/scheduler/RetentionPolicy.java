package org.dspace.testgraph.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Explicit, caller-owned retention policy for {@link TestHistoryRepository}
 * (SPEC §7, PLAN M3): keep a bounded number of executions per test and drop
 * rows outside a maximum age.
 *
 * <p>Saving never deletes, so the caller decides when retention runs. The
 * policy is applied on demand with an explicit {@code now} (no clock
 * dependency) and combines the repository's two idempotent prunes:
 * {@link TestHistoryRepository#pruneKeepingMostRecent(int)} first, then
 * {@link TestHistoryRepository#pruneOlderThan(Instant)}. Applying the same
 * policy twice deletes nothing the second time.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record RetentionPolicy(int keepPerTest, Duration maxAge) {

    public RetentionPolicy {
        if (keepPerTest < 1) {
            throw new IllegalArgumentException("keepPerTest must be >= 1");
        }
        Objects.requireNonNull(maxAge, "maxAge must not be null");
        if (maxAge.isZero() || maxAge.isNegative()) {
            throw new IllegalArgumentException("maxAge must be positive");
        }
    }

    /**
     * Applies both bounds to the repository.
     *
     * @param repository history store to prune
     * @param now reference instant for the age bound; supplied by the caller
     * @return number of deleted rows across both prunes
     */
    public int applyTo(TestHistoryRepository repository, Instant now) {
        Objects.requireNonNull(repository, "repository must not be null");
        Objects.requireNonNull(now, "now must not be null");
        int deleted = repository.pruneKeepingMostRecent(keepPerTest);
        deleted += repository.pruneOlderThan(now.minus(maxAge));
        return deleted;
    }
}
