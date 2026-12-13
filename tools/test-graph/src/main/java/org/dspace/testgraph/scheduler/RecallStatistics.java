package org.dspace.testgraph.scheduler;

/**
 * Recall statistics for shadow validation.
 *
 * <p>Recall is a proportion ({@code caught failures / all failures}) measured
 * on a finite sample, so its point estimate is not enough to claim a quality
 * target. This class reports the one-sided Clopper-Pearson exact lower bound,
 * the standard conservative interval for a binomial proportion.</p>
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
 * recall lower bound is about {@code 1 - 3 / n}. Reaching a 99% lower bound
 * therefore needs roughly 300 independent failure events: {@code 1 - 3/300 =
 * 0.99}. Fewer events can only prove a weaker bound, which is why the M5
 * protocol fixes a minimum corpus size before measuring.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class RecallStatistics {

    /** Default one-sided confidence level for the lower bound. */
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

    private static final double DEFAULT_ALPHA = 1.0 - DEFAULT_CONFIDENCE;
    private static final int MAX_INVERSE_ITERATIONS = 200;
    private static final double BETA_EPSILON = 1e-15;
    private static final double BETA_TINY = 1e-30;
    private static final int MAX_BETA_ITERATIONS = 300;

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
     * @param successes  number of observed successes, in {@code [0, trials]}
     * @param trials     number of independent trials, {@code >= 0}
     * @param confidence one-sided confidence level, in {@code (0, 1)}
     * @return the exact lower bound in {@code [0, 1]}; 0 when there are no
     *         trials or no successes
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
     * Rule-of-three approximation of the 95% recall lower bound when no
     * failure was missed in {@code trials} independent failure events.
     *
     * <p>{@code max(0, 1 - 3 / trials)}; it is a conservative approximation of
     * {@link #clopperPearsonLowerBound(int, int)} for {@code successes ==
     * trials} and becomes tight for large samples.</p>
     *
     * @param trials number of failure events, {@code >= 0}
     * @return the approximate lower bound in {@code [0, 1)}
     */
    public static double ruleOfThreeLowerBound(int trials) {
        if (trials < 0) {
            throw new IllegalArgumentException("trials must be >= 0");
        }
        if (trials == 0) {
            return 0.0;
        }
        return Math.max(0.0, 1.0 - 3.0 / trials);
    }

    /**
     * Smallest number of failure events that makes the rule-of-three lower
     * bound reach {@code target}, i.e. {@code ceil(3 / (1 - target))}.
     *
     * <p>For a 99% target this is 300, the number quoted by the M5 protocol.</p>
     *
     * @param target desired recall lower bound, in {@code [0, 1)}
     * @return the required number of independent failure events
     */
    public static int failureEventsForLowerBound(double target) {
        if (!Double.isFinite(target) || target < 0.0 || target >= 1.0) {
            throw new IllegalArgumentException("target must be in [0, 1)");
        }
        double events = Math.ceil(3.0 / (1.0 - target) - 1e-9);
        if (events > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("target is too close to 1 for an int count");
        }
        return (int) events;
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
                break;
            }
        }
        return h;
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
