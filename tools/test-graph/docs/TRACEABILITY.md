# Traceability: SPEC → PLAN → TEST

- **Repository:** DSpace/DSpace as configured by the `DSpace` remote (the
  checkout also has `origin` = 4Science/DSpace and `vins-fork` =
  vins01-4science/DSpace). The branch's upstream is
  `vins-fork/task/test-class-graph-phase0`, i.e. the
  `vins01-4science/DSpace` identity named in `PLAN.md`.
- **Branch:** `task/test-class-graph-phase0` at code tip `a25a9415455`
  (2026-12-14), which merges the M2-M6 feature branches and fixes; the verified
  gap rows in §5-§6 were added on later documentation commits.
- **Baseline:** code tip `a25a9415455` (2026-12-14).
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
`tests/run-spring-annotation-checks.sh` exercises them (8 passed, 2026-12-14).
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
primitives are in tree (`MetricsReport`, `MetricsCollector`, `RecallStatistics`,
`ShadowComparison`, `CorpusManifest`, `ReplayHarness`, `ShadowReportCommand` +
tests) with `docs/VALIDATION-PROTOCOL.md` pre-registered. `ExecuteCommand
--metrics` writes `execution-metrics.json` (uploaded behind `TEST_GRAPH_PLAN`)
and `shadow-validation.yml` publishes a shadow report, but no live or corpus
run has been executed, so the rows below are PARTIAL: computed and unit-tested,
not measured on real runs.

| SPEC §11 metric | PLAN M5 reference | TEST / implementation | Status |
| --- | --- | --- | --- |
| Total available tests | Required metrics list (`totalTests`) | `MetricsReport.totalTests`; explicit universe in `MetricsCollector.collect` (`MetricsCollectorTest.mappingCoverageUsesTheExplicitUniverseWhenProvided`); `ExecuteCommand` requires `--universe` and publishes the report behind the flag. No live run. | **PARTIAL** |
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
| Ground truth: rerun, flaky excluded, root-cause taxonomy | M5 task "recall evaluation with rerun-based ground truth"; validation-protocol task | `ReplayHarness` excludes rerun-pass flaky false negatives and separates true positives, `ShadowComparison` classifies false negatives (`ShadowComparisonTest.rerunPassMarksTheFalseNegativeFlaky`, `recordedInfrastructureCauseIsNotUnexplained`, `missedDependencyIsASelectionDefectEvenIfExplained`; `ReplayHarnessTest` 18 tests); no corpus run yet. | **PARTIAL** |
| Clopper–Pearson lower bound / statistical sufficiency | M5 recall task; DoD | `RecallStatistics.clopperPearsonLowerBound` / `failureEventsForLowerBound` (`RecallStatisticsTest.failureEventsAreSizedOnTheExactClopperPearsonBound`); `ReplayHarness` computes `boundMet` and `publicationEligible` from the bound, corpus floor and rerun evidence (`ReplayHarnessTest.boundIsMetExactlyAtThePreRegisteredThreshold`, `aggregateAppliesTheManifestHashAndFloor`); verified against scipy/mpmath reference values in tests, never on real data. | **PARTIAL** |
| Historical-replay harness and corpus rules | M5 "Build the historical-replay harness"; "Write the validation protocol" | `VALIDATION-PROTOCOL.md` (pre-registered) and `ReplayHarness`/`CorpusManifest` (`CorpusManifestTest`, `ReplayHarnessTest.fullReplayRequiresEveryManifestEntryExactlyOnce`); no corpus manifest file and no replay has run. | **PARTIAL** |
| Shadow mode selective-vs-full comparison | M5 "Introduce shadow execution mode"; "Add full-suite comparison" | `ShadowComparison.compare` + `ShadowReportCommand` (`ShadowReportCommandTest` 15 tests) run in `.github/workflows/shadow-validation.yml` against the full reference suite; the workflow has never run. | **PARTIAL** |
| Shadow-mode cost, sample rate, timeout budget | M5 "Budget shadow-mode CI cost..." | `VALIDATION-PROTOCOL.md` §8 and `shadow-validation.yml`: deterministic 10% sample (PR number % 100 < 10), 20 runs/month cap serialized by a concurrency group, 360-minute job timeout, fail-open (`continue-on-error`), artifact-only; the decision body is probed by `run-local-checks.sh`. No live run. | **PARTIAL** |

---

## 3. Acceptance criteria AC01–AC10

SPEC §12: Phase 1 requires AC01–AC04, AC07, AC09, AC10 **and AC11**; AC05, AC06
and AC08 are Phase 2. AC11 is included below as a normal Phase 1 acceptance
criterion even though the brief listed AC01–AC10.

| AC | Phase | Requirement (abridged) | PLAN reference | TEST evidence | Status |
| --- | --- | --- | --- | --- | --- |
| AC01 | 1 | Existing workflows keep working without the new scheduler. | M6 rollout behind a flag (default off); PLAN §13 release criteria. | AC01 harness probe (`ac01` in `run-local-checks.sh`, PASS 2026-12-14): the legacy decision body never reads `TEST_GRAPH_PLAN`/`execution-plan`/`PlanCommand`, all legacy arms issue the same Maven invocations, `affected.sh` keeps its four-file contract, and exactly six plan/history steps are flag-gated (`'false'` default), with `continue-on-error` only on the four artifact steps. Not a live flag-off CI run. | **COVERED** (probe) |
| AC02 | 1 | A production-class change selects tests found through coverage + dependency graph. | Existing TestGraph; M1 consumes `(module, FQCN)`. | Harness F3 stubs the Java tool (tests changed-test provenance only); R2 asserts the Java arm calls `refine`; no end-to-end selection fixture. Planned: PLAN §10 #1–#3. | **PARTIAL** |
| AC03 | 1 | Indirect dependencies are included. | Existing reverse BFS over `class_refs`. | Harness R3 verifies dynamic-dispatch edges are extracted; no end-to-end transitive-selection fixture. Planned: PLAN §10 #2–#3. | **PARTIAL** |
| AC04 | 1 | UT and IT use their respective Maven filters. | Existing `-Dtest`/`-Dit.test`; M1 `TestType`; M6 plan-driven runs. | Harness F3 (`FooIT` → `it.csv`); `MavenRunnerAdapterTest` builds both commands; `ExecuteCommandTest` executes UT and IT groups through `WaveExecutor`, and `ReportAggregatorTest.integrationReportsAreReadFromFailsafeDirectory` pins the Failsafe path. `test-affected.yml:519-548` consumes the plan behind `TEST_GRAPH_PLAN` (default off), so Surefire/Failsafe filtering is still never executed live here. | **PARTIAL** |
| AC05 | 2 | Wave 1 runs while deeper analysis continues. | M2. | `SpeculativeScheduler` accepts late waves while a group runs (`lateWaveSubmittedWhileRunningExecutesAfterItWithoutCancellingIt`); `WaveExecutor` keeps per-identity verdicts of one group (`keepsPerIdentityVerdictsOfOneGroup`); `WaveExecutorParallelTest.poolDispatchRunsUnrelatedGroupsConcurrently`. No asynchronous analysis orchestration, and the plan consumer feeds all waves at once. | **PARTIAL** (M2 code only) |
| AC06 | 2 | Monotonic selection; Phase 1: fallback may only widen. | M2; PLAN §10 #19. | `CandidateMergerTest` (monotonic merge); `fallbackAfterWaveOneWidensWithoutRerunningCompletedTests`, `failureIsPreservedWhenLaterWaveResubmitsTheIdentity`, `duplicateVerdictsKeepTheHighestPrecedenceSoAFailureIsNeverLost`; `ExecuteCommandTest.allGroupsExecuteBeforeExitingWhenOneFails` covers the plan path. The Phase-1 widening rule is tested only at unit level. | **PARTIAL** (M2 code only) |
| AC07 | 1 | Invalid/incomplete analysis triggers conservative execution. | Existing blast/`force_full`/module fallback; M1 plan validation; M6. | Harness S5, S10, R0, S9; invalid plans are rejected by `ExecuteCommand`/`PlanValidatorTest`; plan-level fallback is not implemented. | **PARTIAL** |
| AC08 | 2 | Conflicting IT resources are protected by scheduling. | M4; concurrency tests in PLAN §10. | M4 primitives plus the production `DSpaceIntegrationResourceResolver`: `ResourceLockManagerTest` (exclusive across threads, no deadlock, inversion fails fast), `WorkerPoolTest.unitAndIntegrationCapacityAreIndependent`, `WaveExecutorParallelTest` (shared resource serialized, failed group releases, zero capacity rejected up front, mixed wave), `WaveExecutorResourceIsolationTest` (shared-resource groups never overlap, disjoint groups do), `DSpaceIntegrationResourceResolverTest`, `IntegrationResourceCollisionTest` (4 IT groups, zero overlap, distinct target dirs), and `ExecuteCommandTest` (workers serialize IT and parallelize UT, split rejected before execution, parallel vs sequential reproducibility). | **COVERED in-tree** (no live parallel CI run) |
| AC09 | 1 | Every execution exposes selected/skipped tests, reasons, durations. | M5 (reports), M6 (metrics publication). | `MetricsReport`/`MetricsCollector` carry selected/skipped/executed counts and durations; `ExecuteCommand` writes `execution-metrics.json` and the workflow uploads it behind the flag; `MavenTestRunner` records the Maven-process duration per group (`MavenTestRunnerTest`). No live run, and durations are not per test. | **PARTIAL** |
| AC10 | 1 | Support comparison against a complete test-suite execution. | M5 shadow mode. | `ShadowComparison.compare` + `ReplayHarness` + `ShadowReportCommand` (`ShadowReportCommandTest`) wired into `shadow-validation.yml`, which runs the full reference suite and publishes the report; the workflow has never run and no corpus is measured. | **PARTIAL** |
| AC11 | 1 | Plan deterministic, schema-valid, `(module, FQCN)` identity (user-authored; beyond the AC01–AC10 brief). | M1. | 525 JUnit tests green (2026-12-14): `ExecutionPlanModelTest`, `ExecutionPlanTest`, `MavenRunnerAdapterTest`, `PlanSerializerTest`, `PlanValidatorTest`, `ExecutionPlanBuilderTest`, `PlanCommandTest`, `TestIdentityTest`. | **COVERED** |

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
   `MavenTestRunner` (M2, MF-09) and now consumed by the flag-gated plan
   consumer in `test-affected.yml` (M6, MF-15); residual: live verification
   with the flag on.

---

## 5. Verified gap rows (2026-12-13)

Only SPEC requirements/ACs whose verified status is **PARTIAL** or **MISSING**
are listed. Status comes from the gap analysis checked against the tree, not
from the other docs; PLAN tasks are cited by `PLAN.md` line number. A DONE row
(e.g. §4.3-PLAN, §7-SQLITE, §11-PR-DEF, AC01-AC03, AC11) is omitted.

### 5.1 SPEC §2-§3 (objectives, phase gate)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| §2-F2 | M1 L105, M6 | **PARTIAL** | No Maven module dependency analysis (only sibling `pom.xml` discovery for package prefixes); module identity is now carried by TestGraph (index `test_modules` + `--with-module`). |
| §2-F5 | M2 L179-L182 | **PARTIAL** | Speculative scheduler exists with risk-enrichment wave ordering; fast/deep selection and asynchronous analysis orchestration are still missing, and the plan path is flag-gated. |
| §2-F6 | M4 L295-L304, M6 | **PARTIAL** | Worker pool, module groups and resource primitives are integrated in the `WaveExecutor` pool overloads and in `ExecuteCommand --workers`; the production resolver and the IT collision suite exist. No live parallel CI run. |
| §2-F7 | M3, M2 L181 | **PARTIAL** | History/risk/priority now rank speculative waves (`RiskEnrichmentStage`, `PriorityCalculator`), but `test-affected.yml` does not pass `--history`. |
| §2-F9 | M5 L339-L344 | **PARTIAL** | No measurement in CI and no savings metric. |
| §2-NF1 | M6 L406-L407 | **PARTIAL** | AC01 probe passes locally; no live flag-off CI run. |
| §2-NF5 | M6 | **PARTIAL** | Reproducibility is proven in-process (parallel vs sequential byte-identical results/metrics); no live parallel run. |
| §2-NF7 | M5, M6 L416 | **PARTIAL** | No selection reasons, durations or metrics published; only the plan and affected-list artifacts exist. |
| §3-P1 | M1, M5, M6 | **PARTIAL** | Plan-driven execution and shadow validation of Phase 1 are absent. |
| §3-GATE | M0 L68-L72, M5 | **MISSING** | No M0 measurements, shadow results or savings target. |
| §3-P2 | M2, M3, M4 | **PARTIAL** | Phase 2 primitives exist but none is integrated into the pipeline. |

### 5.2 SPEC §4-§8 (architecture, algorithms, Maven, data model, Spring)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| §4.1-MD | M1 | **MISSING** | No Maven module dependency model or edges in TestGraph. |
| §4.2-TM | M1 L105 | **COVERED in-tree** | `test_modules(test, module)` in the format-1 index (additive, optional), module-tagged `impacted`/`refine --with-module` output, `PlanCommand --selection-graph`, sidecar fallback for moduleless rows. The workflow is not yet wired to it. |
| §4.2-HIST | M3 | **PARTIAL** | History repository ranks waves; retention applied by `ExecuteCommand --retention`; survival across the weekly index rebuild is not wired. |
| §4.2-RES | M4 | **COVERED in-tree** | Resource descriptors/locks integrated in `WaveExecutor` and `ExecuteCommand` with the production `DSpaceIntegrationResourceResolver`; a live parallel CI run is missing. |
| §4.4-EXEC | M2 L187-L188, M6 L408 | **PARTIAL** | `MavenRunnerAdapter`/`MavenTestRunner`/`WaveExecutor` are executed by `ExecuteCommand` behind `TEST_GRAPH_PLAN`; no live run yet. |
| §4.4-MONO | M2 | **PARTIAL** | `CandidateMerger` tested and used by the scheduler; no CI integration (Phase 2). |
| §4.5-REP | M5, M6 L416 | **PARTIAL** | `ExecuteCommand` publishes results/metrics JSON behind the flag and `ShadowReportCommand` publishes the shadow report; no live or corpus run. |
| §4.6-1 | M1 L105 | **PARTIAL** | Module comes from the workflow, not from TestGraph. |
| §4.6-2 | M6 L408 | **PARTIAL** | The plan consumer runs module/type Maven commands when the flag is on, but the legacy arms still derive the filters from `ut.csv`/`it.csv` and own the selection. |
| §5.2-RISK | M3 | **PARTIAL** | Risk scores rank waves; the service-criticality data source is undecided. |
| §5.3-PRIO | M3 | **PARTIAL** | `PriorityCalculator` now implements `Risk/max(Duration,min)`; not enabled in CI. |
| §5.4-FB | M1, M6 | **PARTIAL** | Dependency-analysis failure aborts instead of falling back to the full suite; missing coverage degrades to a class-level union; an invalid plan never gates execution. |
| §7-HIST | M3 | **PARTIAL** | Retention is applied by `ExecuteCommand`; survival across the weekly rebuild is not wired. |
| §7-ENT | M3 | **PARTIAL** | Phase 2 entities are not integrated. |
| §8-SBT | M0/M1 | **PARTIAL** | `properties=` attribute is not modeled. |
| §8-DPS | M0/M1 | **PARTIAL** | Deliberate global wildcard, not precise. |
| §8-CFGCLASS | M0/M1 | **PARTIAL** | No Spring-specific end-to-end selection fixture beyond class literals. |
| §8-MIG | none (MF-03) | **PARTIAL** | `.sql` changes force the full reactor with an explicit reason (conservative mapping, not a migration-to-test mapping). |

### 5.3 SPEC §9-§11 (concurrency, CI, observability)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| §9-WORKERS | M4 L295 | **PARTIAL** | `WorkerPool` is integrated in the `WaveExecutor` pool overloads and `ExecuteCommand --workers`; the legacy gate uses none. |
| §9-UTIT | M4 L297 | **PARTIAL** | `ModuleExecutionGroup` is dispatched through the pool with independent UT/IT capacities in the `WaveExecutor` pool overloads and `ExecuteCommand --workers/--it-workers`. |
| §9-MAXCONC | M4 L295 | **PARTIAL** | Capacity config is used and validated up front by `WaveExecutor` and `ExecuteCommand.validateWorkerSplit`; the gate does not configure a pool yet. |
| §9-RES | M4 L298-L300 | **COVERED in-tree** | Locks integrated in `WaveExecutor` and `ExecuteCommand`; shared IT resources are modelled by `DSpaceIntegrationResourceResolver`; the collision suite passes in-process. |
| §9-AGG | M4 L301-L302 | **PARTIAL** | `ReportAggregator` aggregates Surefire and Failsafe reports through the shared `TestReportLocator` and is unit-tested; no live parallel run aggregates CI reports. |
| §9-ISO | M4 L304 | **PARTIAL** | No `-T` usage (documented why in `MavenTestRunner`); reproducibility is proven in-process (parallel vs sequential byte-identical), not in a live parallel CI run. |
| §10-PR3 | M6 L406 | **PARTIAL** | Plan is off by default. |
| §10-PR4 | M6 L408 | **PARTIAL** | The plan artifact is read and executed when `TEST_GRAPH_PLAN` is on; never enabled live. |
| §10-PR5 | M6 L416 | **PARTIAL** | Metrics JSON is uploaded behind the flag; no live artifact. |
| §10-PR6 | M5 L351 | **PARTIAL** | `shadow-validation.yml` implements the shadow job; it has never run. |
| §10-P2 | M2, M3, M4 | **PARTIAL** | Phase 2 primitives are integrated in the scheduler and `WaveExecutor`; not enabled in the CI path. |
| §10-IDX | M6 L415, MF-04 | **PARTIAL** | `merge-patch` now publishes the index independently of affected-test failures (final gate step); format-v1 artifact pickup by the PR gate is still unverified for merge-patch (MF-11). |
| §11-METRICS | M5 L339-L344 | **PARTIAL** | All 13 metrics are computed and the flag-gated plan consumer writes them; no live run, and durations are group-level Maven-process durations. |
| §11-RECALL | M5 L344 | **PARTIAL** | `ReplayHarness` computes recall and the bound; no gate or report uses a measured value. |
| §11-SHADOW | M5 L351 | **PARTIAL** | Shadow workflow exists; no run. |
| §11-GT | M5 L344 | **PARTIAL** | Ground-truth classification is implemented in `ReplayHarness`; never runs on real data. |
| §11-MDEF | M5 L343 | **PARTIAL** | Selection ratio is not gated anywhere. |
| §11-STAT | M5 L344 | **PARTIAL** | Clopper-Pearson bound is computed and unit-tested; never published from a corpus. |
| §11-CORPUS | M5 L346 | **PARTIAL** | Protocol, manifest schema, replay harness and a registered `corpus-manifest.json` (410 entries, protocol DEVIATION labelled) exist; no replay over it has been executed. |
| §11-COST | M5 L348 | **PARTIAL** | Sample rate, 20/month cap and 360-min timeout are configured in `shadow-validation.yml` and probed locally; no live run. |
| §11-GATE | M5 | **PARTIAL** | No measurement or enforcement. |

### 5.4 SPEC §12-§13 (acceptance criteria, quality gates)

| SPEC ID | PLAN task / milestone | Status | What is missing |
| --- | --- | --- | --- |
| AC04 | M6 L408 | **PARTIAL** | The plan consumer runs per-module/type commands behind the flag, but the flag is off and Surefire/Failsafe filtering has never executed live here. |
| AC05 | M2 | **PARTIAL** | No asynchronous analysis orchestration; the plan consumer feeds all waves at once. |
| AC06 | M2 | **PARTIAL** | Phase 2 integration; the Phase-1 widening rule is tested only at unit level. |
| AC07 | M6 L411 | **PARTIAL** | Plan-level fallback is not in the execution path; dependency-analysis failure aborts. |
| AC08 | M4 | **PARTIAL** | Locks are integrated in the `WaveExecutor` pool overloads, but no production resolver/locks and no IT validation suite. |
| AC09 | M5 L349-L350, M6 L416 | **PARTIAL** | Metrics JSON is published behind the flag; no live run, and durations are group-level Maven-process durations, not per test. |
| AC10 | M5 L351 | **PARTIAL** | Shadow workflow implemented; no shadow or full-suite run yet. |
| §13-QG1 | M6 | **UNVERIFIED** | Needs a live CI run (AC01 probe passes locally). |
| §13-QG4 | M5 L351 | **PARTIAL** | Shadow workflow exists; never run. |
| §13-QG5 | M5 L344, L346 | **PARTIAL** | Replay harness exists; no corpus run and no published lower bound. |
| §13-QG6 | M0 L70, L72 | **PARTIAL** | Recall baseline and savings target are open. |
| §13-QG7 | M5 L351 | **PARTIAL** | Shadow workflow exists; no shadow runs. |
| §13.1-FAIL | M6 L411, M2 L186 | **PARTIAL** | The policy is implemented in the flag-gated plan consumer (`ExecuteCommand`); never exercised live. |
| §13.1-TRUST | M6 L409 | **PARTIAL** | `gate-integrity` only rejects protected-path PRs; it does not validate index provenance (documented split of responsibility, MF-18). |
| §13.1-DIFF | M6 L410 | **DONE** | Diff base is the index `built-from` when verifiable and ancestor of the PR base, unioned with the PR base diff; loud fallbacks (`21632a5dba0`). |

## 6. PLAN milestone coverage

| Milestone | SPEC items it owns | Delivered in tree | Still missing |
| --- | --- | --- | --- |
| M0 | §3-GATE, §13-QG6 | Baseline inspection (§1-§8), harness green. | L68-L72: CI timings, analysis-vs-bootstrap, recall baseline, packaging decision, savings target; M1-M6 started before the gate closed. |
| M1 | §4.1-MD, §4.2-TM, §4.6-1, §7-*, §4.3, §4.4-DET, AC11 | Plan model/serialization/validation, `PlanCommand`, module identity in the index and `--selection-graph`. | L104: packaging decision; workflow wiring of the new selection path. |
| M2 | §2-F5, §4.4-EXEC/MONO, AC05, AC06, §13.1-FAIL (scheduler half) | Scheduler, wave executor (pool overloads), merger, Maven runner; consumed by `ExecuteCommand`. | L179-L182: fast/deep selection, asynchronous orchestration. |
| M3 | §2-F7, §4.2-HIST, §5.2, §5.3, §7-HIST, §7-ENT | History store, flaky analysis, risk/priority, `RiskEnrichmentStage`, retention. | CI enablement (`--history`), criticality source, survival across the weekly rebuild. |
| M4 | §2-F6, §9-WORKERS/UTIT/MAXCONC/RES/AGG/ISO, AC08 | Worker pool, module groups, resource descriptors/locks, production resolver, `ReportAggregator`, collision and reproducibility suites. | A live parallel CI run and `-T` (L304 live side); DoD L329 is proven in-process only. |
| M5 | §2-F9, §4.5-REP, §11-*, AC09, AC10, §13-QG4/5/7 | Metrics, statistics, shadow comparison, corpus schema, protocol, `ReplayHarness`, `ShadowReportCommand`, shadow workflow. | Corpus execution and measured bound, DoD L382. |
| M6 | §4.6-2, §10-PR3/4/5/6, §13.1-*, AC04, AC07, §2-NF1/NF7 | Flagged plan generation + consumer + results/metrics artifacts; merge-patch publication decoupling; step timeouts, concurrency, cancellation/retry test, persisted history. | L409 artifact source/branch provenance, L415 merge-patch pickup (MF-11); live enablement and verification. |
