package org.dspace.testgraph.scheduler;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Enriches a selected candidate with historical intelligence (PLAN M3).
 *
 * <p>The stage joins the M3 primitives into one deterministic decision:
 * {@link TestHistorySource} supplies the rolling duration and failure
 * aggregates, {@link FlakyTestAnalyzer} flags unstable tests,
 * {@link RiskScorer} turns history plus impact into a normalized risk, and
 * {@link PriorityCalculator} turns risk and duration into the SPEC §5.3
 * priority. No clock or database is touched directly: the source is
 * injectable, so tests use fixtures and production passes a
 * {@link TestHistoryRepository}.</p>
 *
 * <p><strong>Impact scale.</strong> Direct impact {@code D} is binary:
 * {@code 1.0} for a {@link ImpactCategory#DIRECT} candidate, {@code 0.0}
 * otherwise. Indirect impact {@code I} is the normalized
 * {@link ImpactReason#severity()} of the non-direct reasons,
 * {@code (severity + 1) / 2.0}, so it is monotone in the documented severity
 * order: {@code TRANSITIVE_DEPENDENCY = 0.5} and
 * {@code RESOURCE_OR_CONFIG_CHANGE = 1.0}. A resource/config change is the
 * least precisely scoped selection and therefore saturates the indirect
 * signal; it can never rank below a transitive dependency.</p>
 *
 * <p><strong>Unknown inputs.</strong> Every missing signal uses the same
 * neutral midpoint {@code 0.5}: H and F through {@link RiskScorer} and service
 * criticality through {@link #DEFAULT_CRITICALITY} (no versioned criticality
 * source exists yet). Duration falls back to the candidate's
 * {@link ExecutionCandidate#estimatedDurationMs()} and only then to zero,
 * where {@link PriorityCalculator}'s floor applies. The candidate's own
 * {@code priority} and {@code riskScore} metadata are deliberately not
 * consumed: they live on a different Phase-1 scale and the stage recomputes
 * both from the SPEC §5.2/§5.3 formulas, so there is exactly one explainable
 * scale.</p>
 *
 * <p>Flaky tests are <em>deprioritized, never dropped</em>:
 * {@link #PRIORITY_ORDER} sorts them after stable tests and their assessment
 * reasons are kept in {@link Enrichment#flakyReasons()}. PLAN M3 requires that
 * historical data never excludes a test already selected by impact analysis,
 * so the stage does not quarantine by omission; the recorded reason lets the
 * report separate them.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class RiskEnrichmentStage {

    /**
     * Criticality signal when no versioned criticality source is available.
     * The neutral midpoint matches the unknown-history defaults of
     * {@link RiskScorer}: an unknown signal is never silently zero.
     */
    public static final double DEFAULT_CRITICALITY = 0.5;

    /**
     * Ranking policy: stable tests first, then higher priority, then identity.
     * Flaky tests are always last so instability cannot jump the queue, but
     * they remain in the order and still execute.
     */
    public static final Comparator<Enrichment> PRIORITY_ORDER =
            Comparator.comparing(Enrichment::flaky)
                    .thenComparing(Enrichment::priority, Comparator.reverseOrder())
                    .thenComparing(Enrichment::identity);

    private final TestHistorySource historySource;
    private final RiskScorer riskScorer;
    private final FlakyTestAnalyzer flakyAnalyzer;
    private final PriorityCalculator priorityCalculator;

    /** Stage with the default risk model, flaky thresholds and duration floor. */
    public RiskEnrichmentStage(TestHistorySource historySource) {
        this(historySource, new RiskScorer(), new FlakyTestAnalyzer(), new PriorityCalculator());
    }

    public RiskEnrichmentStage(
            TestHistorySource historySource,
            RiskScorer riskScorer,
            FlakyTestAnalyzer flakyAnalyzer,
            PriorityCalculator priorityCalculator) {
        this.historySource = Objects.requireNonNull(
                historySource, "historySource must not be null");
        this.riskScorer = Objects.requireNonNull(riskScorer, "riskScorer must not be null");
        this.flakyAnalyzer = Objects.requireNonNull(
                flakyAnalyzer, "flakyAnalyzer must not be null");
        this.priorityCalculator = Objects.requireNonNull(
                priorityCalculator, "priorityCalculator must not be null");
    }

    /** Enriches one candidate; the result is a pure function of the inputs. */
    public Enrichment enrich(ExecutionCandidate candidate) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        TestIdentity identity = candidate.identity();
        Optional<TestHistory> history = historySource.history(identity);
        List<TestExecution> executions = historySource.executions(identity);
        return enrichment(candidate, history, executions);
    }

    /**
     * Enriches one candidate as if no history existed. Used as the safe
     * fallback when the history source fails: historical data may lower the
     * ranking, but it must never block a selected test.
     */
    public Enrichment enrichWithoutHistory(ExecutionCandidate candidate) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        return enrichment(candidate, Optional.empty(), List.of());
    }

    /** Enriches every candidate, preserving the input order. */
    public List<Enrichment> enrichAll(Collection<ExecutionCandidate> candidates) {
        Objects.requireNonNull(candidates, "candidates must not be null");
        return candidates.stream().map(this::enrich).toList();
    }

    /** Enriches and ranks candidates by {@link #PRIORITY_ORDER}. */
    public List<Enrichment> rank(Collection<ExecutionCandidate> candidates) {
        return enrichAll(candidates).stream().sorted(PRIORITY_ORDER).toList();
    }

    private Enrichment enrichment(
            ExecutionCandidate candidate,
            Optional<TestHistory> history,
            List<TestExecution> executions) {
        TestIdentity identity = candidate.identity();
        FlakyTestAnalyzer.Assessment assessment = flakyAnalyzer.analyze(executions);
        double risk = riskScorer.score(
                history.orElse(null),
                directImpact(candidate),
                indirectImpact(candidate),
                DEFAULT_CRITICALITY);
        long durationMs = history.map(historyEntry -> Math.round(historyEntry.averageDurationMs()))
                .orElseGet(() -> candidate.estimatedDurationMs() == null
                        ? 0L
                        : candidate.estimatedDurationMs());
        PriorityScore priority = priorityCalculator.score(identity, risk, durationMs);
        return new Enrichment(
                identity,
                history.isPresent(),
                durationMs,
                priority.risk(),
                priority.priority(),
                assessment.flaky(),
                assessment.reasons());
    }

    private static double directImpact(ExecutionCandidate candidate) {
        return candidate.impactCategory() == ImpactCategory.DIRECT ? 1.0 : 0.0;
    }

    private static double indirectImpact(ExecutionCandidate candidate) {
        ImpactCategory category = candidate.impactCategory();
        if (category == ImpactCategory.DIRECT) {
            return 0.0;
        }
        // (severity + 1) / 2: TRANSITIVE (0) -> 0.5, RESOURCE (1) -> 1.0.
        return (candidate.impactReason().severity() + 1) / 2.0;
    }

    /**
     * Historical decision for one candidate: risk, duration, priority and the
     * flaky verdict with the analyzer's reasons.
     */
    public record Enrichment(
            TestIdentity identity,
            boolean hasHistory,
            long durationMs,
            double riskScore,
            double priority,
            boolean flaky,
            List<String> flakyReasons) {

        public Enrichment {
            Objects.requireNonNull(identity, "identity must not be null");
            Objects.requireNonNull(flakyReasons, "flakyReasons must not be null");
            flakyReasons = List.copyOf(flakyReasons);
            if (durationMs < 0) {
                throw new IllegalArgumentException("durationMs must be >= 0");
            }
            if (!Double.isFinite(riskScore) || riskScore < 0 || riskScore > 1) {
                throw new IllegalArgumentException("riskScore must be within [0, 1]");
            }
            if (!Double.isFinite(priority) || priority < 0) {
                throw new IllegalArgumentException("priority must be finite and >= 0");
            }
        }
    }
}
