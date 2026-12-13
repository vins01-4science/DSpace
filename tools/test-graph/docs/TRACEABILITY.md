# Traceability: SPEC → PLAN → TEST

- **Repository:** DSpace/DSpace as configured by the `DSpace` remote (the
  checkout also has `origin` = 4Science/DSpace and `vins-fork` =
  vins01-4science/DSpace). The branch's upstream is
  `vins-fork/task/test-class-graph-phase0` (3faa5f1e7b5), i.e. the
  `vins01-4science/DSpace` identity named in `PLAN.md`.
- **Branch:** `task/test-class-graph-phase0` (4 local commits, not pushed).
- **Baseline:** HEAD `9e7c6613c15` (2026-12-13).
- **Sources:** `SPEC.md` (§8, §11, §12), `PLAN.md` (M0–M6, §10 Testing
  Strategy), `BASELINE.md`, `STATUS.md`, `tools/test-graph/tests/run-local-checks.sh`,
  `run-index-checks.sh`, `run-spring-annotation-checks.sh`.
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

SPEC §11 lists 13 required metrics. PLAN M5 is the owning milestone. M5 still
has no implementation: M1–M3 scheduler sources exist (committed at
`d782581f650`), but no metrics report is produced or published. The only
execution counters are `affected.sh`'s printed/CSV selection counts.

| SPEC §11 metric | PLAN M5 reference | TEST / implementation | Status |
| --- | --- | --- | --- |
| Total available tests | Required metrics list (`totalTests`) | None yet. `split-tests.sh` enumerates classes per module but publishes no metric. | **MISSING** |
| Selected tests | `selectedTests`; task "Add selected-test metrics" | `affected.sh` prints counts and writes `ut.csv`/`it.csv`/`ut-fqcn.csv`/`it-fqcn.csv` (`affected.sh:303-314`); the PR workflow uploads the `affected-tests` artifact. No structured report. | **PARTIAL** |
| Executed tests | `executedTests` | None aggregated (raw Surefire/Failsafe XML only; `TestExecutionResult` carries durations but no report). | **MISSING** |
| Skipped tests | `skippedTests`; task "Add skipped-test metrics" | `TestExecutionResult.skipped()` exists for empty commands, but no report. | **MISSING** |
| Selection percentage | Task "Add precision calculation ... and selection ratio"; not in the required metrics list | None. | **MISSING** |
| CI duration | `executionDuration`; task "Add execution-duration metrics" | None in-repo (Actions run duration only). | **MISSING** |
| First feedback duration | `firstFeedbackDuration` | None. | **MISSING** |
| Average test duration | No explicit PLAN metric (M3 "average duration" is history, Phase 2) | M3 records durations and a rolling average (`TestHistory.averageDurationMs`), but no M5 metric is published. | **MISSING** |
| Full-suite fallback frequency | `fallbackRate`; task "Add fallback metrics" | None. | **MISSING** |
| Mapping coverage | `mappingCoverage` | None. | **MISSING** |
| Precision | `precision`; task "Add precision calculation (reported, not gated)" | None. | **MISSING** |
| Recall | `recall`; task "Add recall evaluation with rerun-based ground truth ... Clopper-Pearson lower bound" | None. | **MISSING** |
| Regression escape rate | No PLAN task | None. | **MISSING** |

### Supporting §11 requirements (shadow validation)

| Requirement | PLAN reference | TEST / implementation | Status |
| --- | --- | --- | --- |
| Ground truth: rerun, flaky excluded, root-cause taxonomy | M5 task "recall evaluation with rerun-based ground truth"; validation-protocol task | None. | **MISSING** |
| Clopper–Pearson lower bound / statistical sufficiency | M5 recall task; DoD | None. | **MISSING** |
| Historical-replay harness and corpus rules | M5 "Build the historical-replay harness"; "Write the validation protocol" | None. | **MISSING** |
| Shadow mode selective-vs-full comparison | M5 "Introduce shadow execution mode"; "Add full-suite comparison" | None. | **MISSING** |
| Shadow-mode cost, sample rate, timeout budget | M5 "Budget shadow-mode CI cost..." | None. | **MISSING** |

---

## 3. Acceptance criteria AC01–AC10

SPEC §12: Phase 1 requires AC01–AC04, AC07, AC09, AC10 **and AC11**; AC05, AC06
and AC08 are Phase 2. AC11 is included below as a normal Phase 1 acceptance
criterion even though the brief listed AC01–AC10.

| AC | Phase | Requirement (abridged) | PLAN reference | TEST evidence | Status |
| --- | --- | --- | --- | --- | --- |
| AC01 | 1 | Existing workflows keep working without the new scheduler. | M6 rollout behind a flag (default off); PLAN §13 release criteria. | Legacy workflows remain the entry points; no explicit compatibility regression test. | **PARTIAL** |
| AC02 | 1 | A production-class change selects tests found through coverage + dependency graph. | Existing TestGraph; M1 consumes `(module, FQCN)`. | Harness F3 stubs the Java tool (tests changed-test provenance only); R2 asserts the Java arm calls `refine`; no end-to-end selection fixture. Planned: PLAN §10 #1–#3. | **PARTIAL** |
| AC03 | 1 | Indirect dependencies are included. | Existing reverse BFS over `class_refs`. | Harness R3 verifies dynamic-dispatch edges are extracted; no end-to-end transitive-selection fixture. Planned: PLAN §10 #2–#3. | **PARTIAL** |
| AC04 | 1 | UT and IT use their respective Maven filters. | Existing `-Dtest`/`-Dit.test`; M1 `TestType`; M6 plan-driven runs. | Harness F3 (`FooIT` → `it.csv`); `MavenRunnerAdapterTest` builds both commands (162 JUnit green, 2026-12-13). Surefire/Failsafe filtering never executed here. | **PARTIAL** |
| AC05 | 2 | Wave 1 runs while deeper analysis continues. | M2. | `SpeculativeScheduler` accepts late waves while a group runs (`lateWaveSubmittedWhileRunningExecutesAfterItWithoutCancellingIt`); no asynchronous analysis orchestration, no CI wiring. | **PARTIAL** (M2 code only) |
| AC06 | 2 | Monotonic selection; Phase 1: fallback may only widen. | M2; PLAN §10 #19. | `CandidateMergerTest` (monotonic merge); `fallbackAfterWaveOneWidensWithoutRerunningCompletedTests`. The Phase-1 widening rule is tested only at unit level. | **PARTIAL** (M2 code only) |
| AC07 | 1 | Invalid/incomplete analysis triggers conservative execution. | Existing blast/`force_full`/module fallback; M1 plan validation; M6. | Harness S5, S10, R0, S9; plan-level fallback not implemented yet. | **PARTIAL** |
| AC08 | 2 | Conflicting IT resources are protected by scheduling. | M4; concurrency tests in PLAN §10. | None. | **DEFERRED** (M4) |
| AC09 | 1 | Every execution exposes selected/skipped tests, reasons, durations. | M5 (reports), M6 (metrics publication). | None. | **MISSING** |
| AC10 | 1 | Support comparison against a complete test-suite execution. | M5 shadow mode. | None. | **MISSING** |
| AC11 | 1 | Plan deterministic, schema-valid, `(module, FQCN)` identity (user-authored; beyond the AC01–AC10 brief). | M1. | 162 JUnit tests green (Surefire reports, 2026-12-13T13:22): `ExecutionPlanModelTest`, `ExecutionPlanTest`, `MavenRunnerAdapterTest`, `PlanSerializerTest`, `PlanValidatorTest`, `ExecutionPlanBuilderTest`, `TestIdentityTest`. | **COVERED** |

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
3. Average test duration, regression escape rate, and selection percentage in
   the required metric set → M5.
4. Per-class Surefire/Failsafe verdicts in the scheduler → M2 follow-up (MF-09).
