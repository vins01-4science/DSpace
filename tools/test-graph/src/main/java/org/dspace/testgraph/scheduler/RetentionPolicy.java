package org.dspace.testgraph.scheduler;

import java.time.DateTimeException;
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
 * dependency) and is executed by the repository as one transaction:
 * {@link TestHistoryRepository#prune(int, Instant)} applies both bounds and
 * commits only if both succeed. Applying the same policy twice deletes
 * nothing the second time.</p>
 *
 * <p>{@code maxAge} may be larger than the representable {@link Instant}
 * range (for example {@link Duration#ofSeconds(long)} with
 * {@code Long.MAX_VALUE}). The cutoff then saturates to the epoch-millis floor
 * instead of throwing: no stored row can be older, so the age bound deletes
 * nothing and the size bound still applies. The saturation happens before any
 * delete, so a valid policy can never fail after a partial prune.</p>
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
     * Applies both bounds to the repository in one transaction.
     *
     * @param repository history store to prune
     * @param now reference instant for the age bound; supplied by the caller
     * @return number of deleted rows across both bounds
     */
    public int applyTo(TestHistoryRepository repository, Instant now) {
        Objects.requireNonNull(repository, "repository must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return repository.prune(keepPerTest, cutoff(now, maxAge));
    }

    /**
     * Age boundary, saturated to the epoch-millis floor when {@code now - maxAge}
     * falls outside the {@link Instant} range. Executions are stored as epoch
     * milliseconds, so the floor is the smallest cutoff that can be represented:
     * every stored row is newer and nothing is pruned by age.
     */
    static Instant cutoff(Instant now, Duration maxAge) {
        try {
            return now.minus(maxAge);
        } catch (DateTimeException | ArithmeticException overflow) {
            return Instant.ofEpochMilli(Long.MIN_VALUE);
        }
    }
}
