package org.dspace.testgraph.scheduler;

/**
 * Lifecycle of a scheduled candidate.
 *
 * <p>States are totally ordered by precedence
 * {@code FAILED > SKIPPED > DONE > RUNNING > PENDING}.
 * {@link #merge(ExecutionState)} keeps the highest-precedence observation, so
 * the result is independent of observation order. Two points are worth being
 * explicit about:</p>
 *
 * <ul>
 *   <li>{@link #FAILED} always wins: no other state can mask a failure, which
 *       is the guarantee behind "no terminal result is lost".</li>
 *   <li>{@link #SKIPPED} outranks {@link #DONE} by design, so
 *       {@code DONE.merge(SKIPPED) == SKIPPED}. That is the only case where a
 *       terminal result is replaced, and it never turns a success into a
 *       failure or hides one.</li>
 * </ul>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public enum ExecutionState {
    PENDING(0),
    RUNNING(1),
    DONE(2),
    SKIPPED(3),
    FAILED(4);

    private final int precedence;

    ExecutionState(int precedence) {
        this.precedence = precedence;
    }

    public int precedence() {
        return precedence;
    }

    public boolean isTerminal() {
        return this == DONE || this == FAILED || this == SKIPPED;
    }

    /**
     * Merges this state with an incoming one using the total precedence order.
     *
     * <p>The operation is commutative, associative and idempotent: merging the
     * same observations in any order yields the same state. In particular
     * {@code DONE.merge(FAILED)} and {@code FAILED.merge(DONE)} both yield
     * {@link #FAILED}.</p>
     *
     * @param incoming the newly observed state
     * @return the highest-precedence state of the two
     */
    public ExecutionState merge(ExecutionState incoming) {
        if (incoming == null) {
            throw new IllegalArgumentException("incoming state must not be null");
        }
        return precedence >= incoming.precedence ? this : incoming;
    }
}
