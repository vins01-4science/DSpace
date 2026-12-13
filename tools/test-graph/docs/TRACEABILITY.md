# Traceability: SPEC → PLAN → TEST

- **Repository:** DSpace/DSpace as configured by the `DSpace` remote (the
  checkout also has `origin` = 4Science/DSpace and `vins-fork` =
  vins01-4science/DSpace). The branch's upstream is
  `vins-fork/task/test-class-graph-phase0`, i.e. the
  `vins01-4science/DSpace` identity named in `PLAN.md`.
- **Branch:** `task/test-class-graph-phase0` at code tip `e28495bc508`
  (2026-12-13), which merges the M2/M4/M5/M6 feature branches; the verified gap
  rows in §5-§6 were added on later documentation commits.
- **Baseline:** code tip `e28495bc508` (2026-12-13).
- **Sources:** `SPEC.md` (§8, §11, §12), `PLAN.md` (M0–M6, §10 Testing
  Strategy), `BASELINE.md`, `STATUS.md`, `VALIDATION-PROTOCOL.md`,
  `tools/test-graph/tests/run-local-checks.sh`, `run-index-checks.sh`,
  `run-spring-annotation-checks.sh`, and the scheduler test suite under
  `tools/test-graph/src/test/java/org/dspace/testgraph/scheduler/`.
- **Rule:** every TEST entry is either an executable check that exists in this
  checkout or is marked as planned/none. Nothing is counted as covered because
  it is described.

## Status legend

| Status | Meaning |
| --- | --- |
| **COVERED** | Implemented and exercised by an executable check in this checkout. |
| **PARTIAL** | Implemented, but only partially, or with no dedicated regression test, or covered only by a conservative fallback. |
| **MISSING** | Required by SPEC, with no implementation and/or no test. |
| **DEFERRED** | Explicitly Phase 2 in SPEC/PLAN. |
| **IN PROGRESS** | Work exists in the working tree but is uncommitted and unverified here. |

`UNVERIFIED` is used when a fact cannot be checked locally (it then says what
is needed).

---

## 1. SPEC §8 — Spring inputs

SPEC §8 requires impact analysis for the inputs below. The ASM pass visits
annotation attributes (`AnnotationCollector`, `TestGraph.java:411`+): class
literals become `class_refs`, and the Spring test annotations contribute
`property_refs`/`config_consumers` (`TestGraph.java:382-390`).
`tests/run-spring-annotation-checks.sh` exercises them (8 passed, 2026-12-13).
Spring XML bean declarations (`bean_refs`, `bean_decls`), property keys
(`property_refs`, `config_keys`) and the curated config-consumer map
(`config_consumers`) remain as before.

| SPEC §8 input | PLAN reference | TEST evidence | Status |
| --- | --- | --- | --- |
| `@SpringBootTest` | Existing impact analysis (no separate PLAN task). | `run-spring-annotation-checks.sh` 1c (`classes` → impacted config class). | **COVERED** |
| `@ContextConfiguration` | Existing impact analysis (no separate PLAN task). | 1b (`classes`); `initializers`/`loader`/`locations` share the same visitor path but have no per-attribute fixture. | **COVERED** (classes fixture) |
| `@Import` | Existing impact analysis (no separate PLAN task). | 1a (`@Import(ConfigA.class)` → impacted `ConfigA.java`). | **COVERED** |
| `@ActiveProfiles` | Existing impact analysis (no separate PLAN task). | 2 (`spring.profiles.active` property impact). | **COVERED** |
| `@TestPropertySource` | Existing impact analysis (no separate PLAN task). | 3 (`properties` → property key) and 4 (`locations` → config file). | **COVERED** |
| `@DynamicPropertySource` | Existing impact analysis (no separate PLAN task). | 5: conservative wildcard (a property/file lookup selects every dynamic-property test). | **PARTIAL** (conservative, not precise) |
| Spring configuration classes | M0 inspect existing config model; M1 changed-class impact. | Existing Java-class impact (coverage + `class_refs`) plus annotation consumer edges; no Spring-specific end-to-end selection fixture. | **PARTIAL** |
| Bean dependencies | Existing `bean_refs`/`bean_decls`; `impacted --bean`/`--beanfile`. | `affected.sh:165` (beanfile) and `affected.sh:243-250` (bean lookups). No harness fixture. | **PARTIAL** (implemented, untested) |
| Application properties | Existing `property_refs`/`config_keys`; `impacted --configfile`. | `affected.sh:161,169-173`. No dedicated fixture; `BLAST_RE` forces full reactor for `dspace/config/` changes (`pipeline-lib.sh:29`). | **PARTIAL** |
| Database migrations | No PLAN task. | `.sql` is unclassified in `affected.sh`; the PR gate and merge-patch fall back to touched-module suites or full reactor (`test-affected.yml:232-290`, `merge-patch.yml:350-356`). 148 `.sql` files under `dspace-api`. | **PARTIAL** (fallback only, no index mapping) |

**Phase 1 caveat (from SPEC §8 itself):** `BLAST_RE` keeps forcing the full
UT+IT reactor for `dspace/config/`, `pom.xml` and `tools/` changes until the
config model is proven complete. The Java-side annotation gap (MF-01) is now
closed; the XML/property path is unchanged.

---

## 2. SPEC §11 — Observability metrics

SPEC §11 lists 13 required metrics. PLAN M5 is the owning milestone. The M5
primitives are now in tree (`MetricsReport`, `MetricsCollector`,
`RecallStatistics`, `ShadowComparison`, `CorpusManifest` + tests, merge
`3c8984078f1`), with `docs/VALIDATION-PROTOCOL.md` pre-registered. Nothing
publishes the report yet and no replay has been executed, so the rows below
are PARTIAL: computed by `MetricsCollector` and unit-tested, not wired into CI.

| SPEC §11 metric | PLAN M5 reference | TEST / implementation | Status |
| --- | --- | --- | --- |
| Total available tests | Required metrics list (`totalTests`) | `MetricsReport.totalTests`; explicit universe in `MetricsCollector.collect` (`MetricsCollectorTest.mappingCoverageUsesTheExplicitUniverseWhenProvided`). No publisher. | **PARTIAL** |
| Selected tests | `selectedTests`; task "Add selected-test metrics" | `MetricsReport.selectedTests` from the plan identities (`MetricsCollectorTest.emptyResultsStillReportTheSelectionAgainstTheUniverse`, `duplicateSelectedIdentitiesCountOnce`); `affected.sh` still writes the CSV selection. | **PARTIAL** |
| Executed tests | `executedTests` | `MetricsReport.executedTests` (`MetricsCollectorTest.countsTerminalStates`). | **PARTIAL** |
| Skipped tests | `skippedTests`; task "Add skipped-test metrics" | `MetricsReport.skippedTests` (`MetricsCollectorTest.countsTerminalStates`, `skippedRowsAreNotPricedWithHistory`). | **PARTIAL** |
| Selection percentage | Task "Add precision calculation ... and selection ratio"; not in the required metrics list | `MetricsReport.selectionPercentage = 100 * selected / universe` (`MetricsCollectorTest.coverageIsOneOnlyWhenTheUniverseEqualsTheSelection`). | **PARTIAL** |
| CI duration | `executionDuration`; task "Add execution-duration metrics" | `MetricsReport.executionDuration` summed over executed results (`MetricsCollectorTest.countsTerminalStates`). | **PARTIAL** |
| First feedback duration | `firstFeedbackDuration` | `MetricsReport.firstFeedbackDuration` (`MetricsCollectorTest.firstFeedbackIsTheFirstResultInCompletionOrder`). | **PARTIAL** |
| Average test duration | No explicit PLAN metric (M3 "average duration" is history, Phase 2) | `MetricsReport.averageTestDuration = executionDuration / executedTests` (`MetricsCollectorTest.historicalDurationsFillUnmeasuredResults`). | **PARTIAL** |
| Full-suite fallback frequency | `fallbackRate`; task "Add fallback metrics" | `MetricsReport.fallbackRate` from the plan reason (`MetricsCollectorTest.fallbackRateIsDerivedFromThePlanReason`). | **PARTIAL** |
| Mapping coverage | `mappingCoverage` | `MetricsReport.mappingCoverage` (`MetricsCollectorTest.mappingCoverageUsesTheExplicitUniverseWhenProvided`). | **PARTIAL** |
| Precision | `precision`; task "Add precision calculation (reported, not gated)" | `MetricsReport.precision` from `MetricsCollector.GroundTruth` (`MetricsCollectorTest.precisionRecallAndEscapeRateComeFromGroundTruth`). | **PARTIAL** |
| Recall | `recall`; task "Add recall evaluation with rerun-based ground truth ... Clopper-Pearson lower bound" | `MetricsReport.recall` (`MetricsCollectorTest.precisionRecallAndEscapeRateComeFromGroundTruth`); `RecallStatisticsTest` checks the bound against reference beta quantiles. | **PARTIAL** |
| Regression escape rate | No PLAN task | `MetricsReport.regressionEscapeRate` (`MetricsCollectorTest.precisionRecallAndEscapeRateComeFromGroundTruth`). | **PARTIAL** |

### Supporting §11 requirements (shadow validation)

| Requirement | PLAN reference | TEST / implementation | Status |
| --- | --- | --- | --- |
| Ground truth: rerun, flaky excluded, root-cause taxonomy | M5 task "recall evaluation with rerun-based ground truth"; validation-protocol task | `ShadowComparison` classifies false negatives and excludes rerun-pass flaky ones (`ShadowComparisonTest.rerunPassMarksTheFalseNegativeFlaky`, `recordedInfrastructureCauseIsNotUnexplained`, `missedDependencyIsASelectionDefectEvenIfExplained`); no replay executed. | **PARTIAL** |
| Clopper–Pearson lower bound / statistical sufficiency | M5 recall task; DoD | `RecallStatistics.clopperPearsonLowerBound` / `failureEventsForLowerBound` (`RecallStatisticsTest.failureEventsAreSizedOnTheExactClopperPearsonBound`); verified against scipy/mpmath reference values in tests. | **PARTIAL** |
| Historical-replay harness and corpus rules | M5 "Build the historical-replay harness"; "Write the validation protocol" | `VALIDATION-PROTOCOL.md` (pre-registered) and `CorpusManifest` / `CorpusManifestTest` (schema, window, minimum size); no harness that replays PRs. | **PARTIAL** |
| Shadow mode selective-vs-full comparison | M5 "Introduce shadow execution mode"; "Add full-suite comparison" | `ShadowComparison.compare` (`ShadowComparisonTest`); no shadow mode in the pipeline. | **PARTIAL** |
| Shadow-mode cost, sample rate, timeout budget | M5 "Budget shadow-mode CI cost..." | `VALIDATION-PROTOCOL.md` §8 (10% sample, 360-minute job timeout, 20 runs/month); not configured in any workflow. | **PARTIAL** |

---

## 3. Acceptance criteria AC01–AC10

SPEC §12: Phase 1 requires AC01–AC04, AC07, AC09, AC10 **and AC11**; AC05, AC06
and AC08 are Phase 2. AC11 is included below as a normal Phase 1 acceptance
criterion even though the brief listed AC01–AC10.

| AC | Phase | Requirement (abridged) | PLAN reference | TEST evidence | Status |
| --- | --- | --- | --- | --- | --- |
| AC01 | 1 | Existing workflows keep working without the new scheduler. | M6 rollout behind a flag (default off); PLAN §13 release criteria. | AC01 harness probe (`ac01` in `run-local-checks.sh`, PASS 2026-12-13): the legacy decision body never reads `TEST_GRAPH_PLAN`/`execution-plan`/`PlanCommand`, all legacy arms issue the same Maven invocations, `affected.sh` keeps its four-file contract, and exactly the two plan steps are flag-gated (`'false'` default) and `continue-on-error`. Not a live flag-off CI run. | **COVERED** (probe) |
| AC02 | 1 | A production-class change selects tests found through coverage + dependency graph. | Existing TestGraph; M1 consumes `(module, FQCN)`. | Harness F3 stubs the Java tool (tests changed-test provenance only); R2 asserts the Java arm calls `refine`; no end-to-end selection fixture. Planned: PLAN §10 #1–#3. | **PARTIAL** |
| AC03 | 1 | Indirect dependencies are included. | Existing reverse BFS over `class_refs`. | Harness R3 verifies dynamic-dispatch edges are extracted; no end-to-end transitive-selection fixture. Planned: PLAN §10 #2–#3. | **PARTIAL** |
| AC04 | 1 | UT and IT use their respective Maven filters. | Existing `-Dtest`/`-Dit.test`; M1 `TestType`; M6 plan-driven runs. | Harness F3 (`FooIT` → `it.csv`); `MavenRunnerAdapterTest` builds both commands (344 JUnit green, 2026-12-13). Surefire/Failsafe filtering never executed here. | **PARTIAL** |
| AC05 | 2 | Wave 1 runs while deeper analysis continues. | M2. | `SpeculativeScheduler` accepts late waves while a group runs (`lateWaveSubmittedWhileRunningExecutesAfterItWithoutCancellingIt`); `WaveExecutor` keeps per-identity verdicts of one group (`keepsPerIdentityVerdictsOfOneGroup`). No asynchronous analysis orchestration, no CI wiring. | **PARTIAL** (M2 code only) |
| AC06 | 2 | Monotonic selection; Phase 1: fallback may only widen. | M2; PLAN §10 #19. | `CandidateMergerTest` (monotonic merge); `fallbackAfterWaveOneWidensWithoutRerunningCompletedTests`, `failureIsPreservedWhenLaterWaveResubmitsTheIdentity`, `duplicateVerdictsKeepTheHighestPrecedenceSoAFailureIsNeverLost`. The Phase-1 widening rule is tested only at unit level. | **PARTIAL** (M2 code only) |
| AC07 | 1 | Invalid/incomplete analysis triggers conservative execution. | Existing blast/`force_full`/module fallback; M1 plan validation; M6. | Harness S5, S10, R0, S9; plan-level fallback not implemented yet. | **PARTIAL** |
| AC08 | 2 | Conflicting IT resources are protected by scheduling. | M4; concurrency tests in PLAN §10. | M4 primitives: `ResourceLockManagerTest.acquireIsExclusiveAcrossThreads`, `oppositeRequestOrdersDoNotDeadlock`, `holdAndWaitInversionFailsFastAndReleasesPartialAcquisitions`; `WorkerPoolTest.unitAndIntegrationCapacityAreIndependent`. Not integrated into the scheduler, no IT validation suite. | **PARTIAL** (M4 primitives only) |
| AC09 | 1 | Every execution exposes selected/skipped tests, reasons, durations. | M5 (reports), M6 (metrics publication). | `MetricsReport`/`MetricsCollector` carry selected/skipped/executed counts and durations (`MetricsCollectorTest`); plan candidates carry `ImpactReason`. No execution path publishes the report. | **PARTIAL** |
| AC10 | 1 | Support comparison against a complete test-suite execution. | M5 shadow mode. | `ShadowComparison.compare` classifies selective vs full-suite outcomes (`ShadowComparisonTest`); no shadow mode or full-suite comparison in CI. | **PARTIAL** |
| AC11 | 1 | Plan deterministic, schema-valid, `(module, FQCN)` identity (user-authored; beyond the AC01–AC10 brief). | M1. | 344 JUnit tests green (2026-12-13): `ExecutionPlanModelTest`, `ExecutionPlanTest`, `MavenRunnerAdapterTest`, `PlanSerializerTest`, `PlanValidatorTest`, `ExecutionPlanBuilderTest`, `PlanCommandTest`, `TestIdentityTest`. | **COVERED** |

---

## 4. Gaps that need a PLAN owner

These rows have no PLAN task to close them (everything else above maps to an
existing milestone task):

1. ~~Spring annotation attributes from SPEC §8 (`@SpringBootTest`,
   `@ContextConfiguration`, `@Import`, `@ActiveProfiles`,
   `@TestPropertySource`, `@DynamicPropertySource`)~~ → delivered in the
   impact-analysis engine (annotation attribute visitor, `94e1d99de69`) and
   closed as MF-01; `@DynamicPropertySource` stays a conservative wildcard.
2. Database-migration impact → propose M1 impact model (currently fallback only).
3. PLAN M5's required-metrics block still omits average test duration and
   regression escape rate, and selection percentage is only a task line; the
   M5 code now computes all 13 SPEC §11 metrics (`MetricsReport`), so this is a
   PLAN-text update (MF-02 residual).
4. ~~Per-class Surefire/Failsafe verdicts in the scheduler~~ → delivered by
   `MavenTestRunner` (M2, MF-09); residual: wire it into `affected.sh`/the CI
   gate (MF-15).

---

## 5. Verified gap rows (2026-12-13)

Only SPEC requirements/ACs whose verified status is **PARTIAL** or **MISSING**
are listed. Status comes from the gap analysis checked against the tree, not
from the other docs; PLAN tasks are cited by `PLAN.md` line number. A DONE row
(e.g. §4.3-PLAN, §7-SQLITE, §11-PR-DEF, AC01-AC03, AC11) is omitted.

### 5.1 SPEC §2-§3 (objectives, phase gate)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| §2-F2 | M1 L105, M6 | **PARTIAL** | No Maven module dependency analysis (only sibling `pom.xml` discovery for package prefixes); module identity is not carried by TestGraph. |
| §2-F5 | M2 L179-L182 | **PARTIAL** | Speculative scheduler exists, but no fast/deep/risk-enrichment selection pipeline, no async analysis orchestration, no CI integration. |
| §2-F6 | M4 L295-L304, M6 | **PARTIAL** | Worker pool/resource primitives are unused by the scheduler; the gate is one Maven invocation, with no concurrent test groups. |
| §2-F7 | M3, M2 L181 | **PARTIAL** | History/risk/priority never reach scheduling; `PriorityCalculator` uses `P(failure)*impact`, not SPEC §5.3. |
| §2-F9 | M5 L339-L344 | **PARTIAL** | No measurement in CI and no savings metric. |
| §2-NF1 | M6 L406-L407 | **PARTIAL** | AC01 probe passes locally; no live flag-off CI run. |
| §2-NF5 | M6 | **PARTIAL** | Execution is still legacy; no reproducibility check. |
| §2-NF7 | M5, M6 L416 | **PARTIAL** | No selection reasons, durations or metrics published; only the plan and affected-list artifacts exist. |
| §3-P1 | M1, M5, M6 | **PARTIAL** | Plan-driven execution and shadow validation of Phase 1 are absent. |
| §3-GATE | M0 L68-L72, M5 | **MISSING** | No M0 measurements, shadow results or savings target. |
| §3-P2 | M2, M3, M4 | **PARTIAL** | Phase 2 primitives exist but none is integrated into the pipeline. |

### 5.2 SPEC §4-§8 (architecture, algorithms, Maven, data model, Spring)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| §4.1-MD | M1 | **MISSING** | No Maven module dependency model or edges in TestGraph. |
| §4.2-TM | M1 L105 | **PARTIAL** | Module is not in the index or TestGraph output; the plan step re-derives it with `find`. |
| §4.2-HIST | M3 | **PARTIAL** | History repository not integrated; retention is caller-owned. |
| §4.2-RES | M4 | **PARTIAL** | Resource descriptors/locks not integrated. |
| §4.4-EXEC | M2 L187-L188, M6 L408 | **PARTIAL** | `MavenRunnerAdapter`/`MavenTestRunner`/`WaveExecutor` have no production caller. |
| §4.4-MONO | M2 | **PARTIAL** | `CandidateMerger` tested; no CI integration (Phase 2). |
| §4.5-REP | M5, M6 L416 | **PARTIAL** | No report is produced from a real run or published. |
| §4.6-1 | M1 L105 | **PARTIAL** | Module comes from the workflow, not from TestGraph. |
| §4.6-2 | M6 L408 | **MISSING** | CI still derives Maven filters from `ut.csv`/`it.csv`, not from the plan. |
| §5.2-RISK | M3 | **PARTIAL** | Not integrated; the service-criticality data source is undecided. |
| §5.3-PRIO | M3 | **PARTIAL** | Formula differs from the SPEC; unused. |
| §5.4-FB | M1, M6 | **PARTIAL** | Dependency-analysis failure aborts instead of falling back to the full suite; missing coverage degrades to a class-level union; an invalid plan never gates execution. |
| §7-HIST | M3 | **PARTIAL** | Retention is caller-owned; survival across the weekly rebuild is not wired. |
| §7-ENT | M3 | **PARTIAL** | Phase 2 entities are not integrated. |
| §8-SBT | M0/M1 | **PARTIAL** | `properties=` attribute is not modeled. |
| §8-DPS | M0/M1 | **PARTIAL** | Deliberate global wildcard, not precise. |
| §8-CFGCLASS | M0/M1 | **PARTIAL** | No Spring-specific end-to-end selection fixture beyond class literals. |
| §8-MIG | none (MF-03) | **MISSING** | `.sql` is unclassified; no migration-to-test impact mapping. |

### 5.3 SPEC §9-§11 (concurrency, CI, observability)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| §9-WORKERS | M4 L295 | **PARTIAL** | `WorkerPool` is not integrated. |
| §9-UTIT | M4 L297 | **PARTIAL** | `ModuleExecutionGroup` is not integrated. |
| §9-MAXCONC | M4 L295 | **PARTIAL** | Capacity config exists but is unused. |
| §9-RES | M4 L298-L300 | **PARTIAL** | Locks not integrated; shared IT resources not identified. |
| §9-AGG | M4 L301-L302 | **PARTIAL** | No CI aggregator and no parallel report aggregation. |
| §9-ISO | M4 L304 | **PARTIAL** | The gate is not parallel; no `-T` usage. |
| §10-PR3 | M6 L406 | **PARTIAL** | Plan is off by default and advisory. |
| §10-PR4 | M6 L408 | **MISSING** | The plan artifact is never read. |
| §10-PR5 | M6 L416 | **PARTIAL** | No metrics publication. |
| §10-PR6 | M5 L351 | **MISSING** | No shadow job; `ShadowComparison` has no caller. |
| §10-P2 | M2, M3, M4 | **PARTIAL** | Only scheduler primitives exist. |
| §10-IDX | M6 L415, MF-04 | **PARTIAL** | `merge-patch` exits 1 on affected-test failure, so the baseline is not advanced. |
| §11-METRICS | M5 L339-L344 | **PARTIAL** | All 13 metrics are computed but never published; CI duration is approximated by summed test durations. |
| §11-RECALL | M5 L344 | **PARTIAL** | No gate or report uses recall. |
| §11-SHADOW | M5 L351 | **MISSING** | No shadow execution in CI. |
| §11-GT | M5 L344 | **PARTIAL** | Ground-truth classification never runs on real data. |
| §11-MDEF | M5 L343 | **PARTIAL** | Selection ratio is not gated anywhere. |
| §11-STAT | M5 L344 | **PARTIAL** | Clopper-Pearson bound is never published; no corpus. |
| §11-CORPUS | M5 L346 | **PARTIAL** | Protocol and manifest schema only; no manifest file, no replay harness, no replay executed. |
| §11-COST | M5 L348 | **PARTIAL** | Sample rate/timeout budget is documented, not configured in any workflow. |
| §11-GATE | M5 | **PARTIAL** | No measurement or enforcement. |

### 5.4 SPEC §12-§13 (acceptance criteria, quality gates)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| AC04 | M6 L408 | **PARTIAL** | The plan-driven path never exercises Surefire/Failsafe. |
| AC05 | M2 | **PARTIAL** | No async analysis orchestration or CI wiring. |
| AC06 | M2 | **PARTIAL** | Phase 2 integration; Phase 1 widening is tested only at unit level. |
| AC07 | M6 L411 | **PARTIAL** | Plan-level fallback is not in the execution path; dependency-analysis failure aborts. |
| AC08 | M4 | **PARTIAL** | Not integrated; no IT validation suite. |
| AC09 | M5 L349-L350, M6 L416 | **PARTIAL** | Nothing is published; `MavenTestRunner` records duration 0. |
| AC10 | M5 L351 | **PARTIAL** | No shadow or full-suite run in CI. |
| §13-QG1 | M6 | **UNVERIFIED** | Needs a live CI run (AC01 probe passes locally). |
| §13-QG4 | M5 L351 | **MISSING** | No shadow mode. |
| §13-QG5 | M5 L344, L346 | **MISSING** | No corpus/replay; no published lower bound. |
| §13-QG6 | M0 L70, L72 | **PARTIAL** | Recall baseline and savings target are open. |
| §13-QG7 | M5 L351 | **MISSING** | No shadow runs. |
| §13.1-FAIL | M6 L411, M2 L186 | **PARTIAL** | Policy exists only in scheduler code; gate arms are single Maven invocations. |
| §13.1-TRUST | M6 L409 | **PARTIAL** | `gate-integrity` only rejects protected-path PRs; it does not validate index provenance. |
| §13.1-DIFF | M6 L410 | **PARTIAL** | The PR gate diffs from the PR base SHA, not from the index `built-from`. |

## 6. PLAN milestone coverage

| Milestone | SPEC items it owns | Delivered in tree | Still missing |
| --- | --- | --- | --- |
| M0 | §3-GATE, §13-QG6 | Baseline inspection (§1-§8), harness green. | L68-L72: CI timings, analysis-vs-bootstrap, recall baseline, packaging decision, savings target; M1-M6 started before the gate closed. |
| M1 | §4.1-MD, §4.2-TM, §4.6-1, §7-*, §4.3, §4.4-DET, AC11 | Plan model/serialization/validation, `PlanCommand`. | L104-L105: packaging decision, direct TestGraph identity. |
| M2 | §2-F5, §4.4-EXEC/MONO, AC05, AC06, §13.1-FAIL (scheduler half) | Scheduler, wave executor, merger, Maven runner. | L179-L182; not wired outside the package. |
| M3 | §2-F7, §4.2-HIST, §5.2, §5.3, §7-HIST, §7-ENT | History store, flaky analysis, risk/priority primitives. | L252, DoD L283; not used by scheduling. |
| M4 | §2-F6, §9-WORKERS/UTIT/MAXCONC/RES/AGG/ISO, AC08 | Worker pool, module groups, resource descriptors/locks. | L298, L301-L302, L304, DoD L329. |
| M5 | §2-F9, §4.5-REP, §11-*, AC09, AC10, §13-QG4/5/7 | Metrics, statistics, shadow comparison, corpus schema, protocol. | L346, L348-L351, DoD L382. |
| M6 | §4.6-2, §10-PR3/4/5/6, §13.1-*, AC04, AC07, §2-NF1/NF7 | Flagged plan generation + artifact. | L408, L410-L412, L415-L418. |
