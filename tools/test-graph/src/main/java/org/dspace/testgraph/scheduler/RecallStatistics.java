package org.dspace.testgraph.scheduler;

/**
 * Recall statistics for shadow validation.
 *
 * <p>Recall is a proportion ({@code caught failures / all failures}) measured
 * on a finite sample, so its point estimate is not enough to claim a quality
 * target. This class reports the lower limit of the two-sided Clopper-Pearson
 * interval at a given confidence: for 95% that is {@code alpha / 2 = 0.025} in
 * each tail, i.e. the same number as the one-sided 97.5% lower bound. It is the
 * standard conservative interval for a binomial proportion.</p>
 *
 * <p>With {@code x} successes out of {@code n} trials and confidence
 * {@code 1 - alpha}, the Clopper-Pearson lower bound is
 * {@code Beta^-1(alpha / 2; x, n - x + 1)} for {@code x > 0}, and {@code 0}
 * for {@code x = 0} (the beta quantile is 0 at the boundary). The bound is
 * exact (it never under-covers), which is why it is preferred over the normal
 * approximation for the small samples of a replay corpus.</p>
 *
 * <p><strong>Rule of three.</strong> When no failure is missed in {@code n}
 * trials, the 95% upper bound on the miss rate is about {@code 3 / n}, so the
 * recall lower bound is about {@code 1 - 3 / n}. It is an optimistic
 * approximation, not a bound: at {@code n = 300} it gives 0.99 while the exact
 * Clopper-Pearson value is 0.98778. Reaching a 99% exact bound needs 368
 * zero-miss failure events, which is why the M5 protocol fixes a minimum
 * corpus size before measuring.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class RecallStatistics {

    /**
     * Default confidence level. The lower bound is computed at
     * {@code alpha / 2}, so 0.95 yields the two-sided 95% interval limit
     * (one-sided 97.5%).
     */
    public static final double DEFAULT_CONFIDENCE = 0.95;

    private static final double[] LANCZOS_COEFFICIENTS = {
        676.5203681218851,
        -1259.1392167224028,
        771.32342877765313,
        -176.61502916214059,
        12.507343278686905,
        -0.13857109526572012,
        9.9843695780195716e-6,
        1.5056327351493116e-7
    };

    private static final int MAX_INVERSE_ITERATIONS = 200;
    private static final double BETA_EPSILON = 1e-15;
    private static final double BETA_TINY = 1e-30;
    private static final int MAX_BETA_ITERATIONS = 10_000;

    private RecallStatistics() {
        // utility class
    }

    /**
     * Clopper-Pearson exact lower bound at 95% confidence.
     *
     * @param successes number of observed successes, in {@code [0, trials]}
     * @param trials    number of independent trials
     * @return the exact lower bound in {@code [0, 1]}
     */
    public static double clopperPearsonLowerBound(int successes, int trials) {
        return clopperPearsonLowerBound(successes, trials, DEFAULT_CONFIDENCE);
    }

    /**
     * Clopper-Pearson exact lower bound for a binomial proportion.
     *
     * <p>This is the lower limit of the two-sided interval at
     * {@code confidence}: {@code alpha / 2} is used in each tail, so 0.95
     * equals a one-sided 97.5% lower bound.</p>
     *
     * @param successes  number of observed successes, in {@code [0, trials]}
     * @param trials     number of independent trials, {@code >= 0}
     * @param confidence confidence level, in {@code (0, 1)}
     * @return the exact lower bound in {@code [0, 1]}; 0 when there are no
     *         trials or no successes
     * @throws IllegalStateException when the incomplete-beta evaluation does
     *                               not converge
     */
    public static double clopperPearsonLowerBound(int successes, int trials, double confidence) {
        if (trials < 0) {
            throw new IllegalArgumentException("trials must be >= 0");
        }
        if (successes < 0 || successes > trials) {
            throw new IllegalArgumentException("successes must be within [0, trials]");
        }
        if (!Double.isFinite(confidence) || confidence <= 0.0 || confidence >= 1.0) {
            throw new IllegalArgumentException("confidence must be in (0, 1)");
        }
        if (trials == 0 || successes == 0) {
            return 0.0;
        }
        double alpha = 1.0 - confidence;
        return inverseRegularizedBeta(alpha / 2.0, successes, trials - successes + 1);
    }

    /**
     * Rule-of-three approximation of the recall lower bound when no failure
     * was missed in {@code trials} independent failure events.
     *
     * <p>{@code max(0, 1 - 3 / trials)}. This is an optimistic approximation,
     * not a valid lower bound: it always exceeds the exact Clopper-Pearson
     * bound for {@code successes == trials} (at 300 events: 0.99 versus
     * 0.98778). Use it for planning, and
     * {@link #clopperPearsonLowerBound(int, int)} for reporting.</p>
     *
     * @param trials number of failure events, {@code >= 0}
     * @return the approximate lower bound in {@code [0, 1)}
     */
    public static double ruleOfThreeApproximation(int trials) {
        if (trials < 0) {
            throw new IllegalArgumentException("trials must be >= 0");
        }
        if (trials == 0) {
            return 0.0;
        }
        return Math.max(0.0, 1.0 - 3.0 / trials);
    }

    /**
     * Smallest number of zero-miss failure events whose exact
     * Clopper-Pearson lower bound reaches {@code target}, i.e. the smallest
     * {@code n} with {@code clopperPearsonLowerBound(n, n) >= target}.
     *
     * <p>Sizing is exact-CP based, not rule-of-three based: for a 99% target
     * this returns 368, the number quoted by the M5 protocol (the rule of
     * three would optimistically say 300). A zero target needs zero events.</p>
     *
     * @param target desired recall lower bound, in {@code [0, 1)}
     * @return the required number of independent failure events
     * @throws IllegalArgumentException when the target is outside
     *                                  {@code [0, 1)} or needs more than an
     *                                  {@code int} count
     */
    public static int failureEventsForLowerBound(double target) {
        if (!Double.isFinite(target) || target < 0.0 || target >= 1.0) {
            throw new IllegalArgumentException("target must be in [0, 1)");
        }
        if (target == 0.0) {
            return 0;
        }
        double alphaHalf = (1.0 - DEFAULT_CONFIDENCE) / 2.0;
        double estimate = Math.ceil(Math.log(alphaHalf) / Math.log(target));
        if (!(estimate <= Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("target is too close to 1 for an int count");
        }
        int events = (int) estimate;
        // The closed form assumes the beta quantile is exact; re-check against
        // the actual implementation so sizing and reporting can never disagree.
        while (events > 0 && clopperPearsonLowerBound(events - 1, events - 1) >= target) {
            events--;
        }
        while (clopperPearsonLowerBound(events, events) < target) {
            if (events == Integer.MAX_VALUE) {
                throw new IllegalArgumentException("target is too close to 1 for an int count");
            }
            events++;
        }
        return events;
    }

    /**
     * Regularized incomplete beta function {@code I_x(a, b)}.
     *
     * <p>Continued-fraction evaluation (modified Lentz), using the symmetry
     * {@code I_x(a, b) = 1 - I_(1-x)(b, a)} when the direct series converges
     * slowly.</p>
     */
    private static double regularizedBeta(double x, double a, double b) {
        if (x <= 0.0) {
            return 0.0;
        }
        if (x >= 1.0) {
            return 1.0;
        }
        double logFactor = logGamma(a + b) - logGamma(a) - logGamma(b)
                + a * Math.log(x) + b * Math.log1p(-x);
        double factor = Math.exp(logFactor);
        if (x < (a + 1.0) / (a + b + 2.0)) {
            return factor * betaContinuedFraction(x, a, b) / a;
        }
        return 1.0 - factor * betaContinuedFraction(1.0 - x, b, a) / b;
    }

    /** Continued fraction for the incomplete beta, modified Lentz method. */
    private static double betaContinuedFraction(double x, double a, double b) {
        double qab = a + b;
        double qap = a + 1.0;
        double qam = a - 1.0;
        double c = 1.0;
        double d = 1.0 - qab * x / qap;
        if (Math.abs(d) < BETA_TINY) {
            d = BETA_TINY;
        }
        d = 1.0 / d;
        double h = d;
        for (int m = 1; m <= MAX_BETA_ITERATIONS; m++) {
            int m2 = 2 * m;
            double aa = m * (b - m) * x / ((qam + m2) * (a + m2));
            d = 1.0 + aa * d;
            if (Math.abs(d) < BETA_TINY) {
                d = BETA_TINY;
            }
            c = 1.0 + aa / c;
            if (Math.abs(c) < BETA_TINY) {
                c = BETA_TINY;
            }
            d = 1.0 / d;
            h *= d * c;
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2));
            d = 1.0 + aa * d;
            if (Math.abs(d) < BETA_TINY) {
                d = BETA_TINY;
            }
            c = 1.0 + aa / c;
            if (Math.abs(c) < BETA_TINY) {
                c = BETA_TINY;
            }
            d = 1.0 / d;
            double delta = d * c;
            h *= delta;
            if (Math.abs(delta - 1.0) < BETA_EPSILON) {
                return h;
            }
        }
        // Never return a silently truncated value: at large n the cap used to
        // produce a "bound" above the point estimate.
        throw new IllegalStateException(
                "incomplete beta continued fraction did not converge after "
                        + MAX_BETA_ITERATIONS + " iterations");
    }

    /**
     * Inverse of {@link #regularizedBeta(double, double, double)} by
     * bisection: the function is monotonically increasing in {@code x}, so
     * 200 halvings reach machine precision.
     */
    private static double inverseRegularizedBeta(double p, double a, double b) {
        double low = 0.0;
        double high = 1.0;
        for (int i = 0; i < MAX_INVERSE_ITERATIONS; i++) {
            double middle = (low + high) / 2.0;
            if (regularizedBeta(middle, a, b) < p) {
                low = middle;
            } else {
                high = middle;
            }
        }
        return (low + high) / 2.0;
    }

    /** Lanczos approximation of {@code ln Gamma(z)} for {@code z > 0}. */
    private static double logGamma(double z) {
        if (z < 0.5) {
            return Math.log(Math.PI / Math.sin(Math.PI * z)) - logGamma(1.0 - z);
        }
        double x = 0.99999999999980993;
        double shifted = z - 1.0;
        for (int i = 0; i < LANCZOS_COEFFICIENTS.length; i++) {
            x += LANCZOS_COEFFICIENTS[i] / (shifted + i + 1.0);
        }
        double t = shifted + LANCZOS_COEFFICIENTS.length - 0.5;
        return 0.5 * Math.log(2.0 * Math.PI)
                + (shifted + 0.5) * Math.log(t)
                - t
                + Math.log(x);
    }
}
