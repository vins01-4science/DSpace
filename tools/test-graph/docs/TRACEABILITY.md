# Traceability: SPEC → PLAN → TEST

- **Repository:** DSpace/DSpace as configured by the `DSpace` remote (the
  checkout also has `origin` = 4Science/DSpace and `vins-fork` =
  vins01-4science/DSpace); the `vins01-4science/DSpace` identity named as the
  target in `PLAN.md` is **UNVERIFIED** as this checkout's identity.
- **Branch:** `task/test-class-graph-phase0`
- **Baseline:** HEAD `3faa5f1e7b5` (2026-12-13), plus uncommitted working-tree work
  where explicitly marked.
- **Sources:** `SPEC.md` (§8, §11, §12), `PLAN.md` (M0–M6, §10 Testing
  Strategy), `BASELINE.md`, `tools/test-graph/tests/run-local-checks.sh`.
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

SPEC §8 requires impact analysis for the inputs below. The only Spring-aware
index data today are XML bean declarations (`bean_refs`, `bean_decls`), property
keys (`property_refs`, `config_keys`) and the curated config-consumer map
(`config_consumers`). The ASM pass records an annotation's *type descriptor* as
a class reference but never visits its attributes (`TestGraph.java:223-226`):
`@Import(FooConfig.class)`, `@ContextConfiguration(classes = ...)`,
`@TestPropertySource(properties = ...)` are therefore invisible.

| SPEC §8 input | PLAN reference | TEST evidence | Status |
| --- | --- | --- | --- |
| `@SpringBootTest` | No explicit task. M2 Wave 2 "configuration impact" is Phase 2. | None. Annotation descriptor only (`TestGraph.java:223-226`). | **MISSING** |
| `@ContextConfiguration` | No explicit task. | None. Attribute `classes`/`locations` not visited. | **MISSING** |
| `@Import` | No explicit task. | None. Attribute `value` not visited. | **MISSING** |
| `@ActiveProfiles` | No explicit task. | None. String attributes not modeled. | **MISSING** |
| `@TestPropertySource` | No explicit task. | None. `locations`/`properties` not modeled. | **MISSING** |
| `@DynamicPropertySource` | No explicit task. | None. Methods contributing properties are not modeled. | **MISSING** |
| Spring configuration classes | M0 inspect existing config model; M1 changed-class impact. | Existing Java-class impact (coverage + `class_refs`); no Spring-specific fixture. | **PARTIAL** |
| Bean dependencies | Existing `bean_refs`/`bean_decls`; `impacted --bean`/`--beanfile`. | `affected.sh:129-132` (beanfile) and `affected.sh:200-210` (bean lookups). No harness fixture. | **PARTIAL** (implemented, untested) |
| Application properties | Existing `property_refs`/`config_keys`; `impacted --configfile`. | `affected.sh:66,125-128`. No dedicated fixture; `BLAST_RE` forces full reactor for `dspace/config/` changes (`pipeline-lib.sh:29`). | **PARTIAL** |
| Database migrations | No PLAN task. | `.sql` is unclassified in `affected.sh`; the PR gate and merge-patch fall back to touched-module suites or full reactor (`test-affected.yml:237-262`, `merge-patch.yml:225-247`). 148 `.sql` files under `dspace-api`. | **PARTIAL** (fallback only, no index mapping) |

**Phase 1 caveat (from SPEC §8 itself):** `BLAST_RE` keeps forcing the full
UT+IT reactor for `dspace/config/`, `pom.xml` and `tools/` changes until the
config model is proven complete. That mitigates XML/property configuration
changes, but not a Java-side annotation change such as adding
`@ActiveProfiles` or `@Import` to a class.

---

## 2. SPEC §11 — Observability metrics

SPEC §11 lists 13 required metrics. PLAN M5 is the owning milestone. In this
checkout M5 has no implementation (only M1 scheduler sources exist, uncommitted).

| SPEC §11 metric | PLAN M5 reference | TEST / implementation | Status |
| --- | --- | --- | --- |
| Total available tests | Required metrics list (`totalTests`) | None yet. `split-tests.sh` enumerates classes per module but publishes no metric. | **MISSING** |
| Selected tests | `selectedTests`; task "Add selected-test metrics" | `affected.sh` prints counts and writes `ut.csv`/`it.csv` (`affected.sh:239-241`); the PR workflow uploads the `affected-tests` artifact. No structured report. | **PARTIAL** |
| Executed tests | `executedTests` | None aggregated (raw Surefire/Failsafe XML only). | **MISSING** |
| Skipped tests | `skippedTests`; task "Add skipped-test metrics" | None. | **MISSING** |
| Selection percentage | Task "Add precision calculation ... and selection ratio"; not in the required metrics list | None. | **MISSING** |
| CI duration | `executionDuration`; task "Add execution-duration metrics" | None in-repo (Actions run duration only). | **MISSING** |
| First feedback duration | `firstFeedbackDuration` | None. | **MISSING** |
| Average test duration | No explicit PLAN metric (M3 "average duration" is history, Phase 2) | None. | **MISSING** |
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
| AC04 | 1 | UT and IT use their respective Maven filters. | Existing `-Dtest`/`-Dit.test`; M1 `TestType`; M6 plan-driven runs. | Harness F3 (`FooIT` → `it.csv`); `MavenRunnerAdapterTest` (uncommitted) builds both commands. Surefire/Failsafe filtering never executed here. | **PARTIAL** |
| AC05 | 2 | Wave 1 runs while deeper analysis continues. | M2. | None. | **DEFERRED** (M2) |
| AC06 | 2 | Monotonic selection; Phase 1: fallback may only widen. | M2; PLAN §10 #19. | None. The Phase-1 widening rule is not tested. | **DEFERRED** (M2; Phase-1 rule untested) |
| AC07 | 1 | Invalid/incomplete analysis triggers conservative execution. | Existing blast/`force_full`/module fallback; M1 plan validation; M6. | Harness S5, S10, R0, S9; plan-level fallback not implemented yet. | **PARTIAL** |
| AC08 | 2 | Conflicting IT resources are protected by scheduling. | M4; concurrency tests in PLAN §10. | None. | **DEFERRED** (M4) |
| AC09 | 1 | Every execution exposes selected/skipped tests, reasons, durations. | M5 (reports), M6 (metrics publication). | None. | **MISSING** |
| AC10 | 1 | Support comparison against a complete test-suite execution. | M5 shadow mode. | None. | **MISSING** |
| AC11 | 1 | Plan deterministic, schema-valid, `(module, FQCN)` identity (user-authored; beyond the AC01–AC10 brief). | M1. | `ExecutionPlanModelTest`, `ExecutionPlanTest`, `MavenRunnerAdapterTest`, `PlanSerializerTest`, `PlanValidatorTest` (all uncommitted). Not executed here → **UNVERIFIED**; needs `mvn -f tools/test-graph/pom.xml test`. | **IN PROGRESS** (uncommitted tests unverified) |

---

## 4. Gaps that need a PLAN owner

These rows have no PLAN task to close them (everything else above maps to an
existing milestone task):

1. Spring annotation attributes from SPEC §8 (`@SpringBootTest`,
   `@ContextConfiguration`, `@Import`, `@ActiveProfiles`,
   `@TestPropertySource`, `@DynamicPropertySource`) → propose M1 (model) and/or
   M2 Wave 2.
2. Database-migration impact → propose M1 impact model (currently fallback only).
3. Average test duration, regression escape rate, and selection percentage in
   the required metric set → M5.
