/**
 * Execution-plan model for the DSpace selective test scheduler.
 *
 * <p>Phase 1 (M1) is a pure model: {@link org.dspace.testgraph.scheduler.ExecutionPlan}
 * is an immutable, versioned artifact made of ordered
 * {@link org.dspace.testgraph.scheduler.ExecutionWave}s, each carrying sorted
 * {@link org.dspace.testgraph.scheduler.ExecutionCandidate}s. A candidate is
 * identified by {@code (module, FQCN)} per SPEC §4.6; its
 * {@link org.dspace.testgraph.scheduler.TestType} is an execution attribute,
 * not part of identity. Every candidate has an
 * {@link org.dspace.testgraph.scheduler.ImpactReason} (which derives its
 * {@link org.dspace.testgraph.scheduler.ImpactCategory}). Priority, risk score,
 * confidence and estimated duration are optional metadata and never drive
 * ordering in Phase 1.</p>
 *
 * <p>Plans are validated by {@link org.dspace.testgraph.scheduler.PlanValidator}
 * and serialized to deterministic JSON by
 * {@link org.dspace.testgraph.scheduler.PlanSerializer}.
 * {@link org.dspace.testgraph.scheduler.MavenRunnerAdapter} turns a selection
 * into a single-pass Maven command, while
 * {@link org.dspace.testgraph.scheduler.CandidateMerger} folds waves into a
 * monotonic snapshot of {@link org.dspace.testgraph.scheduler.ScheduledCandidate}s.</p>
 *
 * <p>Phase 2 speculative execution (M2) builds on the same model:
 * {@link org.dspace.testgraph.scheduler.SpeculativeScheduler} accepts
 * progressively produced waves, merges them monotonically and dispatches them
 * through {@link org.dspace.testgraph.scheduler.WaveExecutor}. The executor
 * groups candidates per module and test type and runs each group once through
 * an injected {@link org.dspace.testgraph.scheduler.TestRunner}, producing
 * terminal {@link org.dspace.testgraph.scheduler.TestExecutionResult}s: a
 * failure is never downgraded, cancelled or lost, and a fallback only widens
 * the selection without re-running completed tests.</p>
 *
 * <p>Phase 2 history intelligence (M3) sits beside the plan model without
 * changing it: {@link org.dspace.testgraph.scheduler.TestHistoryRepository}
 * persists executions in a versioned SQLite store independent from the impact
 * index, {@link org.dspace.testgraph.scheduler.FlakyTestAnalyzer} flags unstable
 * tests conservatively with explicit reasons, and
 * {@link org.dspace.testgraph.scheduler.RiskScorer} /
 * {@link org.dspace.testgraph.scheduler.PriorityCalculator} turn history into an
 * explainable ranking. Missing history uses conservative defaults and never
 * excludes an impacted test. {@link org.dspace.testgraph.scheduler.RiskEnrichmentStage}
 * joins them to speculative scheduling: pending groups are ordered by the
 * SPEC §5.3 priority, flaky tests are deprioritized and reported with their
 * reasons but never excluded, and
 * {@link org.dspace.testgraph.scheduler.RetentionPolicy} makes the caller-owned
 * history retention explicit. {@link org.dspace.testgraph.scheduler.ExecuteCommand}
 * is the production wire-up: {@code --history} orders plan groups by priority
 * and {@code --retention} prunes the store after the run. Priority orders group
 * dispatch only; class order inside one Maven invocation stays with
 * Surefire/Failsafe {@code runOrder}.</p>
 */
package org.dspace.testgraph.scheduler;
