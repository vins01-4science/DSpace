# DSpace Selective Test Execution

## Technical Specification

- **Project:** DSpace – 4Science
- **Target branch:** `task/test-class-graph-phase0`
- **Status:** Proposed
- **Version:** 1.0
- **Technology:** Java 21, Maven, JUnit 5, JaCoCo, ASM, SQLite, GitHub Actions

## 1. Executive Summary

The objective is to evolve the existing DSpace Test Impact Analysis infrastructure into a **Speculative Test Execution Engine**.

The system must identify and execute only tests potentially impacted by a Pull Request, minimizing CI execution time without compromising regression detection.

The implementation must extend the existing infrastructure rather than introduce a parallel test-impact system.

### Existing capabilities to preserve

- Per-test coverage collection through `dspace-test-trace`.
- JaCoCo instrumentation.
- ASM-based dependency analysis.
- SQLite-based coverage and dependency indexes.
- Incremental impact-index updates.
- Line-level impact refinement.
- Existing Maven Surefire and Failsafe integration.
- Existing GitHub Actions workflows.

## 2. Objectives

### Functional objectives

1. Select impacted Unit Tests and Integration Tests.
2. Support Maven multi-module dependencies.
3. Identify direct and transitive test impacts.
4. Support Java source, resource, configuration and dependency changes.
5. Introduce progressive test selection.
6. Execute test groups concurrently.
7. Prioritize tests according to impact, historical failure probability and execution duration.
8. Preserve a safe full-suite fallback.
9. Measure selection effectiveness and execution savings.

### Non-functional objectives

- No regression in test-selection correctness.
- Backward compatibility with existing DSpace workflows.
- No mandatory external commercial service.
- Deterministic test plans for identical inputs and index versions.
- Reproducible CI executions.
- Incremental index updates.
- Observable execution decisions.

## 3. Scope

### In scope (Phase 1 – Core)

- Existing Test Graph infrastructure.
- `dspace-test-trace`.
- Test selection and formal `ExecutionPlan` model.
- Single-pass per-module/type Maven execution.
- CI integration.
- Metrics, reporting, and shadow validation (including a historical-replay harness, see §11).
- A feature flag that keeps the legacy selection path as the default (see §13.1).

### Phase gate

Phase 1 is self-contained: it must be completable, releasable and valuable without any Phase 2 component. Phase 2 starts only after a documented go/no-go decision based on:

- M0 measurement of impact-analysis time vs. Maven/Spring/DB bootstrap time per module and test type.
- Phase 1 shadow-validation results (§11).
- A measured target for CI-time savings (§2, non-functional objectives) that Phase 1 alone fails to reach.

### Deferred to Phase 2 (Post-Validation)

- Speculative multi-wave scheduling (gated on M0 analysis-vs-bootstrap measurements).
- Persistent test history and risk-based prioritization.
- Parallel resource-aware execution across modules.

### Out of scope for initial implementation

- Replacing Maven.
- Replacing JaCoCo.
- Replacing ASM.
- Replacing SQLite.
- Introducing mandatory machine learning.
- Rewriting existing test suites.
- Changing application runtime architecture.

## 4. Target Architecture

The architecture consists of five logical layers.

### 4.1 Impact Analysis Layer

Responsibilities:

- Git diff analysis.
- Changed-file classification.
- Java dependency analysis.
- Reverse dependency traversal.
- Line-level impact refinement.
- Spring configuration impact.
- Maven module dependency analysis.

Existing `TestGraph` functionality must be reused.

### 4.2 Test Metadata Layer

Responsibilities:

- Test-to-class coverage.
- Test-to-module mapping.
- UT/IT classification.
- Test identity (module + fully-qualified class name, see §4.6).
- Historical execution duration (Phase 2).
- Historical failures (Phase 2).
- Resource dependencies (Phase 2).

The existing SQLite representation remains the authoritative source for coverage and dependency mappings.

### 4.3 Test Selection Layer

Produces an immutable, versioned execution plan.

Each candidate must include:

- Test class.
- Maven module.
- Test type.
- Impact reason.
- Impact category.
- Priority.
- Estimated duration.
- Confidence metadata.

### 4.4 Execution Layer

In **Phase 1**, `ExecutionPlan` is a single-wave, deterministic artifact: candidates are sorted by (module, test type, impact category, fully-qualified class name), and Maven execution remains **single-pass per module and test type (UT/IT)** to avoid paying Maven reactor and Spring/DB bootstrap overhead multiple times. Plan order is informational: Surefire/Failsafe `-Dtest`/`-Dit.test` lists do not guarantee execution order (that is governed by `runOrder`), so Phase 1 makes no priority-driven ordering claim. Risk-based priority (§5.2, §5.3) is Phase 2.

In **Phase 2** (only if M0 measurements show deep impact analysis exceeds Maven bootstrap time), the engine evolves to execute progressively generated test candidates in waves:

Execution waves:

**Wave 1 – Direct Impact**

- Directly affected tests.
- Modified test classes.
- Tests directly covering changed production classes.

**Wave 2 – Transitive Impact**

- Tests affected through reverse dependency traversal.
- Module-level dependencies.
- Spring configuration and resource impact.

**Wave 3 – Risk Enrichment**

- Historically correlated failures.
- Critical tests.
- Previously unmapped tests in affected scopes.
- Additional candidates identified by conservative rules.

Selection must be monotonic:

```text
Selected(W1) ⊆ Selected(W1 ∪ W2) ⊆ Selected(W1 ∪ W2 ∪ W3)
```

Already-running tests must not be cancelled merely because later analysis changes their priority.

### 4.5 Reporting Layer

Collects:

- Selected tests.
- Executed tests.
- Skipped tests.
- Test failures.
- Execution durations.
- Selection reasons.
- Fallback reasons.
- Index version.
- Execution wave.
- Full-suite comparison metrics.

### 4.6 Test Identity

A test is identified by the pair `(module, fully-qualified class name)`. Simple class names are not unique across modules and must not be used as plan keys.

- `ExecutionPlan` consumes `(module, FQCN)` directly from `TestGraph` (avoiding lossy simple-name reverse resolution), while `affected.sh` continues emitting `ut.csv`/`it.csv` for backward compatibility.
- Maven filters are derived from the plan per module (`-Dtest`/`-Dit.test`), never the other way round.
- UT/IT classification keeps the existing rule (`IT*`, `*IT`, `*ITCase` → IT).

## 5. Core Algorithms

### 5.1 Change Impact

Let:

- `C` = changed classes.
- `G` = dependency graph.
- `T` = all known tests.
- `Cov(t)` = classes covered by test `t`.

Affected classes:

```text
Affected(C) = C ∪ ReverseClosure(C)
```

Initial selection:

```text
Selected = { t ∈ T | Cov(t) ∩ Affected(C) ≠ ∅ }
```

The implementation must account for deleted and renamed classes, resources, configuration changes and dependency changes.

### 5.2 Risk Scoring (Phase 2)

Requires persistent history (§7). Not implemented, and not normative, in Phase 1. `S` (service criticality) needs an explicit data source (e.g. a versioned criticality map) and `H`/`F` must be defined so they are not the same signal counted twice, before M3 starts.

Introduce a normalized risk score:

```text
Risk(t) = 0.35D + 0.25I + 0.20H + 0.10S + 0.10F
```

Where:

- `D` = direct impact.
- `I` = indirect impact.
- `H` = historical failure correlation.
- `S` = service criticality.
- `F` = failure frequency.

All inputs must be normalized between 0 and 1.

This formula is an initial configurable heuristic.

Risk scoring determines execution priority. It must not be used to exclude otherwise impacted tests.

### 5.3 Execution Priority (Phase 2)

```text
Priority(t) = Risk(t) / max(Duration_t, min_duration_ms)
```

Higher-priority tests should execute earlier.

Missing historical `Duration_t` must use a conservative non-zero default (e.g., `1000 ms`) to prevent division by zero or `NaN`.

### 5.4 Conservative Fallback

The engine must select the full relevant suite when:

- No valid baseline index is available.
- Index schema is incompatible.
- Dependency analysis fails.
- Unknown production changes cannot be classified safely.
- Coverage data is missing for affected scopes.
- Maven dependency changes cannot be resolved.
- The execution plan is invalid.

If an index exists but no affected tests are identified, the existing touched-module fallback must be preserved.

## 6. Maven Integration

The implementation must respect the existing DSpace Maven properties.

Unit Tests:

```bash
-DskipUnitTests=false
```

Integration Tests:

```bash
-DskipIntegrationTests=false
```

Unit Test filtering:

```bash
-Dtest=<test-class-list>
```

Integration Test filtering:

```bash
-Dit.test=<test-class-list>
```

The implementation must preserve:

- Existing Maven lifecycle requirements.
- Existing Surefire configuration.
- Existing Failsafe configuration.
- Existing JaCoCo properties.
- Existing module execution semantics (including upstream `mvn test-compile` / `install -DskipTests` or `-am` when running per-module `-pl` invocations).

No global change to fork configuration is permitted without performance and compatibility validation.

## 7. Data Model

The initial implementation should reuse SQLite for coverage and dependency data.

New metadata may be added through backward-compatible schema migrations.

`index_version` is a content hash of the index (not a label), so that identical inputs plus identical index yield byte-identical plans. Non-deterministic fields (`created_at`, `plan_id`) are excluded from plan-equality checks.

**History storage (Phase 2 blocker).** The impact index is a GitHub Actions artifact rebuilt weekly from scratch and patched only on `main`; PR runs, especially from forks, cannot write to it. Persistent history therefore must NOT be assumed to live inside `impact-index.sqlite`. M3 must first decide the persistence mechanism (e.g. a separate history artifact merged on `main`, or a dedicated store), its retention, and how it survives the weekly rebuild.

Phase 1 entities: `ExecutionPlan`, `ExecutionCandidate`. Phase 2 entities: `TestExecution`, `TestHistory`.

Logical entities:

### TestExecution (Phase 2)

- `execution_id`
- `commit_sha`
- `module`
- `test_class`
- `test_type`
- `status`
- `duration_ms`
- `executed_at`

### TestHistory (Phase 2)

- `test_class`
- `module`
- `execution_count`
- `failure_count`
- `average_duration_ms`
- `last_execution`
- `last_failure`

### ExecutionPlan

- `plan_id` (runtime metadata, excluded from canonical deterministic JSON)
- `commit_sha` (JSON: `commit`)
- `base_sha`
- `schema_version`
- `index_version` (content hash)
- `strategy` (`SINGLE_PASS` in Phase 1; `SPECULATIVE` in Phase 2)
- `created_at` (runtime metadata, excluded from canonical deterministic JSON)
- `confidence`
- `fallback_reason`
- `waves` (list of `ExecutionWave`, each containing `ExecutionCandidate` items)

### ExecutionCandidate

- `plan_id` (runtime metadata, optional in JSON)
- `test_class`
- `module`
- `test_type` (`UNIT` / `INTEGRATION`)
- `impact_category`
- `wave` (optional/single-wave in Phase 1)
- `priority` (optional/nullable in Phase 1)
- `risk_score` (optional/nullable in Phase 1)
- `impact_reason`
- `estimated_duration_ms` (optional/nullable in Phase 1)

## 8. Spring Boot Integration

The system must support impact analysis for:

- `@SpringBootTest`
- `@ContextConfiguration`
- `@Import`
- `@ActiveProfiles`
- `@TestPropertySource`
- `@DynamicPropertySource`
- Spring configuration classes.
- Bean dependencies.
- Application properties.
- Database migrations.

When configuration impact cannot be determined precisely, the engine must include all potentially affected integration tests in the relevant module. Note: in Phase 1, `pipeline-lib.sh` `BLAST_RE` (trade-off G8) continues to force a full UT+IT reactor fallback on `dspace/config/`, `pom.xml`, and `tools/` changes until the config model is proven complete.

## 9. Concurrency and Resource Isolation

Parallel execution must support:

- Independent Maven module workers.
- Separate UT and IT execution groups.
- Configurable maximum concurrency.
- Resource-aware scheduling.
- Test report aggregation.

Tests sharing exclusive resources must not execute concurrently.

Resources may include:

- Database schemas.
- Fixed ports.
- Shared filesystem locations.
- External test environments.
- Shared message brokers.

Parallel execution must not compromise test isolation.

Worker capacity is per test type (UT and IT have separate capacities): a wave whose groups need a test type with zero configured capacity is rejected as a whole before any group runs, so the results of already executed groups are never discarded.

Concurrent Maven workers must not share the same `target/` directory or external services (DB, Solr, fixed ports) without explicit workspace/container isolation; prefer Maven's native reactor parallelism (`-T`) where safe.

## 10. CI Integration

The existing workflows must remain the entry points.

Primary workflows:

- `test-affected.yml`
- `merge-patch.yml`
- `build.yml`
- `impact-index.yml`
- `gate-integrity.yml`

**Phase 1 PR flow:**

1. Download baseline impact index (unchanged).
2. Run impact analysis (unchanged `affected.sh`).
3. Build and validate the `ExecutionPlan` (single wave).
4. Execute per-module/type Maven runs from the plan (legacy fallbacks unchanged).
5. Aggregate results and publish plan + metrics.
6. In shadow mode, additionally run the full reference suite and compare (§11).

**Phase 2 target flow** (only after the phase gate in §3):

1. Download baseline impact index.
2. Calculate fast impact.
3. Generate Wave 1.
4. Start Wave 1 execution.
5. Calculate deep impact.
6. Generate Wave 2.
7. Add historical risk candidates.
8. Generate Wave 3.
9. Execute remaining candidates.
10. Aggregate results.
11. Publish metrics.

Index maintenance must remain separate from functional test success.

A successful index update must never convert a failed functional test execution into a successful PR gate.

## 11. Observability

Required metrics:

- Total available tests.
- Selected tests.
- Executed tests.
- Skipped tests.
- Selection percentage.
- CI duration.
- First feedback duration.
- Average test duration.
- Full-suite fallback frequency.
- Mapping coverage.
- Precision.
- Recall.
- Regression escape rate.

Definitions:

```text
Precision = TP / (TP + FP)
Recall    = TP / (TP + FN)
```

Recall is the primary quality metric.

A shadow mode must compare selective execution against full-suite execution before selective execution becomes the sole PR gate.

**Ground truth.** A false negative is a test class that is not selected, fails in the full-suite run, and still fails after rerun (flaky failures that pass on rerun are recorded separately and excluded from recall). A false negative is "unexplained" until a root cause is recorded (flaky, infrastructure, genuinely missed dependency). Only the last category is a selection defect.

**Metric definitions.** `TP` = selected test that fails (after rerun) in the full suite; `FN` = unselected test that fails; `FP` = selected test that passes. Because most PRs have no failing tests, `Precision` is reported but is not a gate; the gated and reported efficiency metric is `selection ratio = selected / total`.

**Statistical sufficiency.** Recall `>= 99%` at 95% confidence with zero FN requires about 300 independent failure events (rule of three: upper bound on miss rate ≈ 3/n). The report must publish the Clopper-Pearson lower bound on recall, not only the point estimate. If the corpus is smaller, the bound is stated and full-suite execution is retained.

**Corpus.** Live PR sampling alone is too slow to reach that size. Shadow validation therefore also uses a historical-replay harness (past merged PRs/commits checked out at known SHAs, selective vs. full run), and may be complemented by seeded faults. Minimum corpus size, sampling rule and window are fixed in the M5 validation protocol before measurement starts.

**Cost.** Shadow mode roughly doubles CI cost on sampled PRs; the sample rate and the workflow timeout budget are configured explicitly.

Selective execution may become the sole gate only when: `0` unexplained FN attributable to selection defects, and the recall lower bound meets the target above.

## 12. Acceptance Criteria

Criteria are tagged by phase. Phase 1 release requires AC01–AC04, AC07, AC09, AC10 and AC11. AC05, AC06 and AC08 apply to Phase 2 only.

**AC01 – Existing compatibility**

Existing DSpace test workflows must continue working without enabling the new scheduler.

**AC02 – Impact correctness**

A modification to a production class must select tests identified through the existing coverage and dependency graph.

**AC03 – Transitive dependencies**

Indirect dependencies must be included.

**AC04 – Unit and Integration Test separation**

UT and IT must use their respective Maven filtering mechanisms.

**AC05 – Progressive execution (Phase 2)**

Wave 1 must be executable while deeper impact analysis is running.

**AC06 – Monotonic selection (Phase 2; in Phase 1 only the fallback-widening rule applies)**

Later waves may add tests but cannot remove already selected tests. In Phase 1, any fallback may only widen the selection relative to the plan.

**AC07 – Safe fallback**

Invalid or incomplete analysis must trigger conservative execution.

**AC08 – Resource safety (Phase 2)**

Conflicting integration-test resources must be protected by scheduling constraints.

**AC09 – Reporting**

Every execution must expose selected tests, skipped tests, reasons and durations.

**AC10 – Shadow validation**

The system must support comparison against a complete test-suite execution.

## 13. Quality Gates

Initial rollout requirements:

- No known regression in existing CI workflows.
- Zero unexplained missing candidates in deterministic impact fixtures.
- 100% full-suite fallback for configured unsafe change categories.
- Shadow-mode validation before enforcing selective-only execution.
- Recall target of at least 99% (95% confidence lower bound, see §11) on the defined validation corpus, with full-suite fallback retained.
- Documented baseline of the current selector's recall and savings, so Phase 1 is shown to be no worse.
- No unexplained differences between selective and full-suite results.

These are engineering acceptance targets, not claims of achieved performance.

### 13.1 Rollout controls

- A feature flag (default off) selects the new plan path; the legacy path stays the default until shadow validation passes. Rollback is switching the flag off.
- **Failure policy:** if a wave/run fails, remaining planned runs still execute so the PR shows the full picture; the PR gate fails if any run fails. Running tests are never cancelled by later analysis.
- **Artifact trust:** the baseline index decides what is skipped. Its provenance (source workflow, branch, commit, `built-from`) is validated before use and covered by `gate-integrity.yml`; an unverifiable index triggers the full-suite fallback.
- The baseline diff is computed from the index's `built-from` commit, not only from the PR merge-base; shallow fetches that cannot resolve it trigger the fallback.

**AC11 – Plan correctness (Phase 1).** A plan is deterministic for identical inputs and index, validates against its schema, and uses `(module, FQCN)` identity.

## 14. Design Principles

1. Extend existing DSpace infrastructure.
2. Reuse JaCoCo and ASM.
3. Preserve SQLite coverage compression.
4. Prefer deterministic analysis over speculative heuristics.
5. Use risk scoring for prioritization, not unsafe exclusion.
6. Fail safe.
7. Keep index maintenance independent of test success.
8. Measure correctness before optimizing execution time.

---

*End of Specification*
