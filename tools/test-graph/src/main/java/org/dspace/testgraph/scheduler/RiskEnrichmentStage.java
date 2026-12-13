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
 * <p>Impact is derived from the {@link ImpactCategory} already carried by the
 * candidate: a DIRECT candidate contributes {@code 1.0} direct impact, a
 * TRANSITIVE one {@code 1.0} indirect impact, a RESOURCE one {@code 0.5}
 * indirect impact. Criticality defaults to {@value #DEFAULT_CRITICALITY}
 * because no versioned criticality source is part of the plan model yet.
 * Missing history uses the conservative {@link RiskScorer} defaults and the
 * {@link PriorityCalculator} duration floor, so it never excludes a test.</p>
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

    /** Criticality signal when no versioned criticality source is available. */
    public static final double DEFAULT_CRITICALITY = 0.0;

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
        FlakyTestAnalyzer.Assessment assessment =
                flakyAnalyzer.analyze(historySource.executions(identity));
        double risk = riskScorer.score(
                history.orElse(null),
                directImpact(candidate),
                indirectImpact(candidate),
                DEFAULT_CRITICALITY);
        long durationMs = history.map(h -> Math.round(h.averageDurationMs())).orElse(0L);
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

    /** Enriches every candidate, preserving the input order. */
    public List<Enrichment> enrichAll(Collection<ExecutionCandidate> candidates) {
        Objects.requireNonNull(candidates, "candidates must not be null");
        return candidates.stream().map(this::enrich).toList();
    }

    /** Enriches and ranks candidates by {@link #PRIORITY_ORDER}. */
    public List<Enrichment> rank(Collection<ExecutionCandidate> candidates) {
        return enrichAll(candidates).stream().sorted(PRIORITY_ORDER).toList();
    }

    private static double directImpact(ExecutionCandidate candidate) {
        return candidate.impactCategory() == ImpactCategory.DIRECT ? 1.0 : 0.0;
    }

    private static double indirectImpact(ExecutionCandidate candidate) {
        return switch (candidate.impactCategory()) {
            case DIRECT -> 0.0;
            case TRANSITIVE -> 1.0;
            case RESOURCE -> 0.5;
        };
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
