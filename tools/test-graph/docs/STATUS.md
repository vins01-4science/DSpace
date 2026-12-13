# Test-Graph Status

- **Date:** 2026-12-13
- **Branch:** `task/test-class-graph-phase0` (tracks
  `vins-fork/task/test-class-graph-phase0` at `3faa5f1e7b5`)
- **Local commits (4 feature commits, not pushed; plus this status update):**
  `94e1d99de69`, `d782581f650`, `3652bda4444`, `9e7c6613c15`
- **Working tree:** uncommitted docs edits from this pass; untracked root review
  notes (`A2-REFERENCES.md`, `ROUND3-ADVERSARIAL-REVIEW.md`,
  `ROUND4-FIX-PLAN.md`)
- **Published baseline:** `impact-index` artifact from run `37292277650`
  (vins01-4science/DSpace, head `3faa5f1e7b5`): `root-index.sqlite`
  18,579,456 bytes, 5,857 tests, 14,857 class refs. It is **legacy** (no
  `meta.format_version`, `PRAGMA user_version=0`): the consumer exits 3, so the
  PR gate runs the full reactor until a new baseline is published.

## Milestones

| Milestone | Status | Evidence |
| --- | --- | --- |
| M0 Baseline | **Partial** | `BASELINE.md` §§1-9; open: CI timings, analysis-vs-bootstrap, recall baseline, packaging decision, savings target |
| M1 Execution plan model | **Partial** | `scheduler/`: `ExecutionPlan`/`ExecutionCandidate`/`ExecutionWave`, `TestType`, `ImpactReason`, `FallbackReason`, `PlanValidator`, `PlanSerializer`, `ExecutionPlanBuilder`, `MavenRunnerAdapter`; 162 JUnit green. Not wired into `TestGraph.java`/`affected.sh`. |
| M2 Speculative scheduler | **Partial** | `TestRunner`, `TestExecutionTask`/`Result`, `WaveExecutor`, `SpeculativeScheduler`, `WaveDispatcher`; fake runner only; MF-09 group-verdict false-green risk; no worker pool |
| M3 Historical intelligence | **Partial** | `TestHistoryRepository` (separate SQLite, versioned schema), `FlakyTestAnalyzer`, `RiskWeights`/`Inputs`/`Scorer`, `PriorityScore`/`Calculator`; not used by scheduling |
| M4 Parallel/resource-aware | **Missing** | no worker pool, resource locks or report aggregation |
| M5 Metrics/shadow/replay | **Missing** | no metrics report, shadow mode or replay harness |
| M6 CI rollout | **Missing** | no plan generation, feature flag or plan-driven runs in `test-affected.yml`; only CI hardening landed |

## Delivered infrastructure

- **Index format v1:** `meta.format_version=1`, `source_commit`, `content_hash`;
  `PRAGMA user_version=1`; exit-code-3 contract for legacy/mismatched indexes;
  `ut-fqcn.csv`/`it-fqcn.csv` sidecars.
- **Impact analysis:** cross-module static edges for project packages with a
  class-level marker; Spring annotation attributes (`@Import`,
  `@ContextConfiguration`, `@SpringBootTest`, `@ActiveProfiles`,
  `@TestPropertySource`, `@DynamicPropertySource` wildcard).
- **CI hardening:** scheduler JUnit tests in `tooling-checks.yml` (JDK 21),
  `SOURCE_COMMIT` wiring, `built-from` ancestry validation, SHA validation and
  random heredoc delimiter, exact-FQCN report assertion with simple-name floor,
  stale report purge in `merge-patch.yml`, exit-3 handling for a legacy baseline.

## Validation (last results, 2026-12-13)

| Command | Result |
| --- | --- |
| `mvn -f tools/test-graph/pom.xml test` | 162 tests, 0 failures, 0 errors, 0 skipped (Surefire reports 13:22; not re-run in this docs pass) |
| `bash tools/test-graph/tests/run-index-checks.sh` | 167 passed, 0 failed (exit 0) |
| `bash tools/test-graph/tests/run-spring-annotation-checks.sh` | 8 passed, 0 failed (exit 0) |
| `bash tools/test-graph/tests/run-local-checks.sh` | ALL LOCAL CHECKS PASSED (exit 0, run alone) |

A concurrent run of the three harnesses produced one transient `R2 affected.sh
run crashed`; sequential runs pass (root cause not investigated).

## Next actions (top 5)

1. Rebuild the `impact-index` baseline with the new format (`impact-index.yml`)
   so PRs stop falling back to the full reactor (MF-11).
2. Parse Surefire/Failsafe reports per class in `WaveExecutor` and fail a
   selected-but-absent class instead of trusting the group exit code (MF-09).
3. Wire the plan into `test-affected.yml` behind a default-off flag with
   rollback, and add the AC01 compatibility test (M6, MF-06).
4. Close the M0 gate: CI timings, analysis-vs-bootstrap, recall baseline,
   packaging decision record, savings target (§9).
5. Build M5 metrics + replay/shadow harness; then M4 parallel execution.

## Blockers and open risks

- M0 gate open while M1-M3 are delivered (MF-05).
- Legacy published baseline disables selective execution until rebuilt (MF-11).
- `gate-integrity.yml` + a single CODEOWNER protect `tools/`, `.github/` and
  `pom.xml`: pushing/approving the four local commits on GitHub is unverified.
