# DSpace Selective Test Execution

## Implementation Plan

- **Target repository:** `vins01-4science/DSpace`
- **Target branch:** `task/test-class-graph-phase0`
- **Specification:** `SPEC.md`
- **Approach:** Incremental implementation, backward-compatible.

## 1. Implementation Strategy

The implementation must extend the existing Test Graph infrastructure.

Do not create a second coverage collector, dependency analyzer or independent impact index.

The Phase 1 objective is to put a formal, deterministic `ExecutionPlan` between the existing impact selection and Maven execution, and to validate selection quality in shadow mode. The progressive scheduler (waves, history, parallelism) is Phase 2 and starts only after the phase gate defined in `SPEC.md` §3.

Phase 1 must be completable and releasable without any Phase 2 component.

### Existing components to preserve

- `tools/test-graph/TestGraph.java`
- `tools/test-graph/affected.sh`
- `tools/test-graph/phase-all.sh`
- `tools/test-graph/phase-module.sh`
- `tools/test-graph/split-tests.sh`
- `tools/test-graph/pipeline-lib.sh`
- `dspace-test-trace`
- `.github/workflows/test-affected.yml`
- `.github/workflows/merge-patch.yml`
- `.github/workflows/build.yml`
- `.github/workflows/impact-index.yml`
- `.github/workflows/gate-integrity.yml`
- `.github/workflows/tooling-checks.yml`
- `tools/test-graph/tests/run-local-checks.sh`

Exact source locations and interfaces must be verified against the target branch before implementation.

## 2. Milestone Overview

| Milestone | Objective | Phase | Priority |
| --- | --- | --- | --- |
| M0 | Baseline analysis, measurements, regression fixtures, phase-gate data | Phase 1 | P0 |
| M1 | Execution plan model (single wave) | Phase 1 | P0 |
| M5 | Metrics, replay harness and shadow validation | Phase 1 | P0 |
| M6 | Single-pass CI rollout behind a feature flag | Phase 1 | P1 |
| M2 | Speculative scheduler | Phase 2 (Post-Validation) | P1 |
| M3 | Historical intelligence | Phase 2 (Post-Validation) | P1 |
| M4 | Parallel resource-aware execution | Phase 2 (Post-Validation) | P1 |

## 3. M0 – Baseline Analysis

### Objective

Understand and freeze the current behavior before modifying it.

### Tasks

- [x] Inspect `TestGraph.java`.
- [x] Inspect `dspace-test-trace`.
- [x] Inspect SQLite schema.
- [x] Inspect `affected.sh`.
- [x] Inspect UT and IT filtering.
- [x] Inspect index generation.
- [x] Inspect incremental merge workflow.
- [x] Inspect baseline artifact retrieval.
- [x] Identify existing test execution contracts.
- [ ] Record representative baseline execution times from Actions history (full rebuild, merge patch, PR gate, first feedback, fallback frequency).
- [ ] Measure, per module and test type, impact-analysis time vs. Maven reactor + Spring/DB bootstrap time (input to the Phase 2 gate).
- [ ] Measure the recall and selection ratio of the current selector by replaying historical commits against full-suite results (baseline for "no worse").
- [ ] Decide the build/packaging model for `tools/test-graph/` (multi-file Java needs compilation on JDK 21; single-file source launch does not support multiple files) and how `run.sh` and CI invoke it.
- [ ] Define a target for CI-time savings and the go/no-go criteria for Phase 2.
- [x] Run `run-local-checks.sh` green on a machine with the tool jars (2026-12-13, `9e7c6613c15`).

### Deliverables

- Existing architecture diagram.
- Current data-flow diagram.
- SQLite schema documentation.
- Existing workflow execution matrix.
- Regression fixtures.
- Baseline CI metrics.
- Analysis-vs-bootstrap measurement report.
- Baseline recall/savings report of the current selector.
- Packaging decision record.
- Savings target and Phase 2 go/no-go criteria.

### Definition of Done

The current impact-selection behavior can be reproduced locally and in CI.

All measurements above are recorded. M1 does not start until the CI-timing, packaging and baseline-recall items in M0 are closed.

No implementation change is made before the baseline behavior is documented.

## 4. M1 – Execution Plan Model

### Objective

Introduce a formal execution plan between impact analysis and Maven execution.

### Tasks

- [ ] Implement the packaging model decided in M0.
- [ ] Define test identity as `(module, FQCN)` consumed directly from `TestGraph` (preserving `affected.sh` `ut.csv`/`it.csv` only for backward compatibility).
- [x] Define `ExecutionPlan`.
- [x] Define `ExecutionCandidate`.
- [x] Define `ExecutionWave`.
- [x] Define `TestType`.
- [x] Define `ImpactReason`.
- [x] Define `FallbackReason`.
- [x] Add JSON serialization.
- [x] Add plan validation.
- [x] Add deterministic sorting.
- [x] Add plan schema versioning.

### Suggested classes

```text
tools/test-graph/
    scheduler/
        ExecutionPlan.java
        ExecutionCandidate.java
        ExecutionWave.java
        TestType.java
        ImpactReason.java
        FallbackReason.java
        PlanValidator.java
        PlanSerializer.java
```

### Example execution plan

```json
{
  "schemaVersion": 1,
  "commit": "abc123",
  "baseSha": "def456",
  "indexVersion": "sha256:<content-hash>",
  "strategy": "SINGLE_PASS",
  "confidence": "HIGH",
  "fallbackReason": null,
  "waves": [
    {
      "id": 1,
      "type": "SINGLE_PASS",
      "tests": [
        {
          "module": "dspace-api",
          "testClass": "org.dspace.content.ItemServiceTest",
          "testType": "UNIT",
          "reason": "DIRECT_IMPACT",
          "impactCategory": "DIRECT",
          "estimatedDurationMs": null
        }
      ]
    }
  ]
}
```

### Definition of Done

- Existing impact results can be serialized into an execution plan.
- Plan generation is deterministic (byte-identical for identical inputs and index; `created_at`/`plan_id` excluded).
- `indexVersion` is a content hash.
- Invalid plans are rejected.
- Plans carry no priority/risk ordering claim in Phase 1.
- Existing selection scripts remain operational.

## 5. M2 – Speculative Execution Scheduler (Phase 2 – Post-Validation)

### Objective

Execute test waves progressively without waiting for the entire impact-analysis pipeline.

### Tasks

- [ ] Implement fast selection.
- [ ] Implement deep selection.
- [ ] Implement risk-enrichment selection.
- [ ] Implement asynchronous analysis orchestration.
- [x] Implement test deduplication.
- [x] Implement monotonic candidate merging.
- [x] Implement execution status tracking.
- [x] Implement failure propagation.
- [x] Implement Maven execution adapters.
- [x] Preserve UT/IT separation.

### Suggested classes

```text
scheduler/
    SpeculativeScheduler.java
    WaveExecutor.java
    TestExecutionTask.java
    TestExecutionResult.java
    CandidateMerger.java
    MavenTestRunner.java
```

### Scheduling requirements

**Wave 1:**

- Directly impacted tests.
- Modified test classes.
- Tests requiring immediate feedback.

**Wave 2:**

- Transitive impact.
- Configuration impact.
- Module dependency impact.

**Wave 3:**

- Historical failures.
- Critical test groups.
- Conservative additional candidates.

### Execution safety

- Do not cancel tests already running because of subsequent analysis.
- Do not silently discard test failures.
- Do not merge incompatible execution plans.
- Do not execute duplicate candidates.
- Preserve failure status across all waves.

### Definition of Done

A test can start execution before deep analysis completes.

All selected candidates are eventually accounted for.

## 6. M3 – Historical Intelligence (Phase 2 – Post-Validation)

### Objective

Introduce persistent execution history without external commercial dependencies.

### Tasks

- [x] Define separate persistent history store (not inside `impact-index.sqlite`) and its schema migrations.
- [x] Store execution duration.
- [x] Store test outcomes.
- [x] Store failure history.
- [x] Calculate rolling average duration.
- [x] Calculate failure frequency.
- [x] Detect potentially flaky tests.
- [x] Introduce configurable risk scoring.
- [ ] Use historical duration for scheduling.

### Suggested classes

```text
history/
    TestHistoryRepository.java
    TestExecutionHistory.java
    DurationHistory.java
    FailureHistory.java
    FlakyTestAnalyzer.java
    RiskScorer.java
```

### Initial risk model

```text
Risk =
    0.35 * DirectImpact
  + 0.25 * IndirectImpact
  + 0.20 * HistoricalRisk
  + 0.10 * Criticality
  + 0.10 * FailureFrequency
```

The model must be configurable.

Historical data must not exclude tests already selected by impact analysis.

### Definition of Done

The scheduler can rank candidates using historical execution data.

Missing history does not prevent test execution.

## 7. M4 – Parallel and Resource-aware Execution (Phase 2 – Post-Validation)

### Objective

Improve execution throughput while preserving Integration Test isolation.

### Tasks

- [x] Implement configurable worker limits.
- [x] Group tests by Maven module.
- [x] Separate UT and IT workers.
- [ ] Identify shared IT resources.
- [x] Implement resource metadata.
- [x] Implement resource locks.
- [ ] Aggregate Surefire reports.
- [ ] Aggregate Failsafe reports.
- [x] Handle worker failures.
- [ ] Preserve reproducible execution plans.

### Suggested classes

```text
scheduler/
    WorkerPool.java
    ResourceLockManager.java
    ResourceDescriptor.java
    ModuleExecutionGroup.java
    ReportAggregator.java
```

### Constraints

Parallelism must be configurable.

Tests sharing exclusive resources must not execute concurrently.

Database, ports, shared filesystems and external test services must be considered.

Concurrent Maven workers must use isolated `target/` directories or workspaces (do not run concurrent `mvn` processes on the same checkout); prefer Maven's native `-T` reactor parallelism where applicable.

### Definition of Done

Parallel execution does not introduce resource collisions in the integration-test validation suite.

## 8. M5 – Metrics and Shadow Validation

### Objective

Validate the effectiveness of selective execution before enforcing it as the only PR test gate.

### Tasks

- [x] Add selected-test metrics.
- [x] Add skipped-test metrics.
- [x] Add execution-duration metrics.
- [x] Add fallback metrics.
- [x] Add precision calculation (reported, not gated) and selection ratio.
- [x] Add recall evaluation with rerun-based ground truth (flaky failures separated) and the Clopper-Pearson lower bound.
- [x] Add full-suite comparison.
- [ ] Build the historical-replay harness (past merged PRs at known SHAs, selective vs. full).
- [x] Write the validation protocol (minimum corpus size, sampling rule, window, root-cause taxonomy for false negatives) before measuring.
- [ ] Budget shadow-mode CI cost, sample rate and timeouts.
- [ ] Publish JSON reports.
- [ ] Add GitHub Actions artifacts.
- [ ] Introduce shadow execution mode.

### Required metrics

```text
totalTests
selectedTests
executedTests
skippedTests
executionDuration
firstFeedbackDuration
fallbackRate
mappingCoverage
precision
recall
```

### Shadow mode

For each validation PR (running selective and full-suite in **separate CI jobs** to stay within GitHub Actions' 360-minute job timeout, supplemented by seeded/historical fault injection since merged PRs rarely fail CI):

1. Generate a selective execution plan.
2. Execute selected tests.
3. Execute the full reference suite.
4. Compare results.
5. Identify failures present in skipped tests.
6. Record potential false negatives.
7. Produce a validation report.

### Definition of Done

The engine can demonstrate its selection quality against full-suite execution over the corpus defined in the validation protocol, with `0` unexplained false negatives attributable to selection defects and a recall lower bound (95% confidence) of at least 99%. If the corpus cannot reach that bound, the bound is reported and full-suite execution is retained.

Selective execution is not yet the only PR gate.

## 9. M6 – CI Single-pass Rollout (Phase 1)

### Objective

Integrate the execution plan into the existing PR workflow behind a feature flag, with single-pass per module/type execution. Wave execution and concurrent deep analysis belong to M2 (Phase 2).

### Files to modify

```text
.github/workflows/
    test-affected.yml      (plan generation, flag, shadow job)
    gate-integrity.yml     (only if needed for index/plan provenance checks)
    tooling-checks.yml     (new fixtures)
tools/test-graph/tests/run-local-checks.sh
```

`build.yml`, `merge-patch.yml` and `impact-index.yml` change only if a specific task requires it, and the change is justified in the PR.

### Tasks

- [x] Add execution-plan generation.
- [x] Add the feature flag (default off) and document rollback.
- [ ] Execute per-module/type Maven runs from the plan.
- [ ] Validate baseline provenance (source, branch, `built-from`); fall back to full suite if unverifiable.
- [ ] Compute the diff from `built-from`; fall back when shallow fetch cannot resolve it.
- [ ] Define and test the failure policy (all planned runs execute; gate fails on any failure).
- [ ] Aggregate results.
- [x] Preserve full-suite fallback.
- [x] Preserve baseline index retrieval.
- [ ] Preserve incremental index maintenance.
- [ ] Publish execution metrics.
- [ ] Add workflow-level timeouts.
- [ ] Validate cancellation and retry behavior.

### CI rules

The PR workflow must retain existing behavior:

- Missing baseline: full-suite fallback.
- No affected tests: touched-module fallback.
- Unsafe changes: conservative fallback (`BLAST_RE` in `pipeline-lib.sh`).
- Test failure: PR failure.
- Index update failure: separately reported infrastructure failure.
- `gate-integrity.yml`: currently guards PR path changes (`.github/`, `tools/`, `dspace-test-trace/`, `pom.xml`); any artifact provenance checks are added in M6 if needed.

### Definition of Done

The plan-based path operates in shadow mode successfully, with the flag off by default, and can subsequently be enabled for selective PR execution.

## 10. Testing Strategy

### Unit tests

- Reverse dependency traversal.
- Candidate merging.
- Wave generation.
- Risk scoring.
- Priority calculation.
- Plan validation.
- Test deduplication.
- Fallback decision logic.

### Integration tests

- Maven multi-module selection.
- Surefire class filtering.
- Failsafe class filtering.
- SQLite index loading.
- SQLite schema migration.
- Incremental index update.
- Report aggregation.

### Regression tests

Test cases must include:

1. Direct production class modification.
2. Indirect dependency modification.
3. Interface modification.
4. Deleted class.
5. Renamed class.
6. Changed resource.
7. Changed Spring configuration.
8. Changed Maven dependency.
9. Missing coverage.
10. Missing baseline.
11. Empty impact selection.
12. Mixed Unit Test and Integration Test selection.
13. Merge commit / rebased PR and shallow `fetch-depth`.
14. Stale or expired baseline (retention 90 days) and baseline older than the PR base.
15. Change in `dspace-api` selecting ITs in `dspace-server-webapp` (cross-module).
16. Added and removed test classes; new production class with no baseline coverage.
17. Duplicate simple class names across modules.
18. Index schema mismatch and `force_full` from unresolvable reflection.
19. Fallback only widens the selection, never narrows it.
20. Plan determinism (byte-identical re-generation).

### Concurrency tests (Phase 2, M4)

- Two independent modules execute concurrently.
- Two tests sharing an exclusive resource are serialized.
- Worker failure propagates correctly.
- Duplicate tests execute only once.
- Late candidates are added without losing earlier results.

## 11. Suggested Implementation Order

Recommended development sequence:

#### Phase 1

| Order | Task | Dependency |
| --- | --- | --- |
| 1 | M0 measurements, packaging decision, regression fixtures | None |
| 2 | ExecutionPlan model + test identity | 1 |
| 3 | Plan serialization, validation, determinism | 2 |
| 4 | Maven runner adapter (single pass per module/type) | 3 |
| 5 | Metrics + replay harness + validation protocol | 3 |
| 6 | CI shadow job integration (feature-flagged off) | 4, 5 |
| 7 | Shadow validation (live CI + historical replay) | 6 |
| 8 | CI selective-gate promotion (after shadow validation) | 7 |

#### Phase 2 (only after the phase gate)

| Order | Task | Dependency |
| --- | --- | --- |
| 9 | Candidate merger, Wave 1/2 scheduler | 8 |
| 10 | History persistence decision + schema | 8 |
| 11 | Risk scoring, Wave 3 scheduler | 9, 10 |
| 12 | Resource locking | 4 |
| 13 | Parallel execution | 12 |

## 12. Risks and Mitigations

| Risk | Mitigation |
| --- | --- |
| False-negative test selection | Conservative fallback and shadow validation |
| Incomplete dependency graph | Include unknown impacted scopes |
| Flaky tests | Historical tracking and separate reporting |
| Maven reactor conflicts | Module-aware execution |
| Database contention | Resource locking |
| Excessive parallelism | Configurable worker limits |
| Index incompatibility | Schema versioning |
| CI timeouts | Wave-level and workflow-level timeouts |
| Inconsistent reports | Central result aggregation |
| Recall target statistically unprovable on live PRs | Replay harness, published confidence bound, fallback retained |
| Flaky tests distort ground truth | Rerun-based classification, separate reporting |
| Shadow mode doubles CI cost | Sampling rate, timeout budget |
| Stale or tampered baseline artifact | Provenance validation, `gate-integrity.yml`, fallback |
| History lost on weekly index rebuild | Persistence decided before M3; history kept outside the rebuilt index |
| Phase 1 gives no measurable saving | Savings target and go/no-go defined in M0 |

## 13. Release Criteria

### Phase 1

- Existing DSpace workflows remain compatible; flag off reproduces legacy behavior.
- Existing impact analysis continues to work.
- Execution plans are deterministic and use `(module, FQCN)` identity.
- All selected tests are accounted for.
- Failures cannot be hidden by index maintenance.
- Shadow-mode results meet the recall lower bound in `SPEC.md` §11, and are no worse than the M0 baseline.
- Full-suite fallback is tested.
- Operational metrics are available.

### Phase 2 (additional)

- Progressive execution is operational (AC05, AC06).
- Resource isolation is validated (AC08).
- Persistent history survives the weekly index rebuild.

## 14. Final Deliverables

#### Phase 1

1. Extended TestGraph implementation.
2. Execution plan model.
3. Maven execution adapter (single pass).
4. CI workflow integration behind a feature flag.
5. Regression test suite and replay harness.
6. Metrics and shadow-validation report.
7. Updated technical documentation.

#### Phase 2

1. Speculative scheduler.
2. Historical intelligence repository.
3. Resource-aware worker scheduler.
4. Concurrency test suite.

---

*End of Implementation Plan*
