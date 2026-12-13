# Test-Graph Status

- **Date:** 2026-12-13
- **Branch:** `task/test-class-graph-phase0` (tracks
  `vins-fork/task/test-class-graph-phase0`)
- **Tip:** `e28495bc508` is the code tip (the M4, M5 and M6 feature branches
  merged on top of `1a790baa8c6`); this documentation update is committed on
  top of it. The GitHub evidence sections below were measured at the
  `9d7ce0099f3`/`1a790baa8c6` snapshot. Remote tracking state was not
  re-checked in this pass; the two throwaway probe commits `5a98b153c6f`,
  `dcb5cb773fe` were dropped locally and may remain on the remote until a
  force push.
- **Working tree:** the documentation changes of this pass are committed;
  untracked local notes: `A2-REFERENCES.md`, `ROUND3-ADVERSARIAL-REVIEW.md`,
  `ROUND4-FIX-PLAN.md` at the root and `tools/test-graph/docs/HANDOFF.md`
- **Latest baseline artifact:** format-v1 `impact-index` from run `49113938816`
  (SUCCESS, ~16 min, tip `9d7ce0099f3`): `root-index.sqlite` 51,650,560 bytes,
  `meta.format_version=1`, `PRAGMA user_version=1`, 5,184 tests, 27,975 class
  refs. The previous legacy artifact (run `37292277650`, 18,579,456 bytes,
  5,857 tests, 14,857 refs, no `meta.format_version`) is kept in
  `BASELINE.md` §7 for comparison.

## Milestones

| Milestone | Status | Evidence |
| --- | --- | --- |
| M0 Baseline | **Partial** | `BASELINE.md` §§1-9; open: CI timings, analysis-vs-bootstrap, recall baseline, packaging decision, savings target |
| M1 Execution plan model | **Partial** | `scheduler/`: `ExecutionPlan`/`ExecutionCandidate`/`ExecutionWave`, `TestType`, `ImpactReason`, `FallbackReason`, `PlanValidator`, `PlanSerializer`, `ExecutionPlanBuilder`, `MavenRunnerAdapter`, `PlanCommand` (emits a validated plan JSON from a selection). Still not wired into `TestGraph.java`/`affected.sh`. |
| M2 Speculative scheduler | **Partial** | `SpeculativeScheduler`, `WaveExecutor`, `WaveDispatcher`, `TestExecutionTask`, `TestExecutionResult`, `MavenTestRunner`, `MavenRunnerAdapter`. MF-09 is fixed **in the scheduler**: per-class Surefire/Failsafe report verdicts, stale-report purge, path confinement, 64 MB report cap, exit code only as a downgrade; `WaveExecutor` merges duplicate verdicts by `ExecutionState` precedence. Not wired into `affected.sh` or the CI gate (the gate keeps its own per-FQCN report assertion). |
| M3 Historical intelligence | **Partial** | `TestHistoryRepository` (separate SQLite, versioned schema), `FlakyTestAnalyzer`, `RiskWeights`/`Inputs`/`Scorer`, `PriorityScore`/`Calculator`; not used by scheduling |
| M4 Parallel/resource-aware | **Partial** | Merge `15d2d17f1a1`: `WorkerPool` (UT/IT capacities, failure handling), `ModuleExecutionGroup`, `ResourceDescriptor`, `ResourceLockManager` (lock-order inversion detection) + their tests. Not integrated into `SpeculativeScheduler`/`WaveExecutor`; no report aggregator beyond `MavenTestRunner`'s per-class parsing. |
| M5 Metrics/shadow/replay | **Partial** | Merge `3c8984078f1`: `MetricsReport`, `MetricsCollector` (all 13 SPEC §11 metrics), `RecallStatistics` (Clopper-Pearson lower bound, exact sizing), `ShadowComparison`, `CorpusManifest`, `docs/VALIDATION-PROTOCOL.md` + tests. Not integrated into the pipeline; no replay has been executed. |
| M6 CI rollout | **Partial** | Merge `e28495bc508`: `PlanCommand`, `TEST_GRAPH_PLAN` (default `false`) in `test-affected.yml` with plan artifact upload and `continue-on-error`, AC01/AC02 probes in `run-local-checks.sh`. The plan never decides which tests run: the legacy arms still do, so there is no plan-driven execution yet. |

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
  stale report purge in `merge-patch.yml`, exit-3 handling for a legacy baseline,
  and AC01/AC02 probes for the default-off M6 plan step (`run-local-checks.sh`).

## Validation (last results, 2026-12-13)

| Command | Result |
| --- | --- |
| `mvn -f tools/test-graph/pom.xml test` | 344 tests, 0 failures, 0 errors, 0 skipped (run on the merged tree in this pass) |
| `bash tools/test-graph/tests/run-index-checks.sh` | 167 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-spring-annotation-checks.sh` | 8 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-local-checks.sh` | ALL LOCAL CHECKS PASSED (204 PASS lines, 0 FAIL, exit 0; run on the merged tree in this pass) |

A concurrent run of the three harnesses produced one transient `R2 affected.sh
run crashed`; sequential runs pass (root cause not investigated).

## GitHub validation (2026-12-13)

- **Actions:** had been disabled on the fork; re-enabled around 13:10 UTC on
  2026-12-13. Push and `pull_request` workflows run afterwards.
- **Push:** feature commits to `vins-fork/task/test-class-graph-phase0`,
  local tip `1a790baa8c6` at that time (now `e28495bc508`). The remote also
  carried two throwaway probe commits (`5a98b153c6f`, `dcb5cb773fe`), dropped
  locally and pending a force push.
- **Impact Index (baseline), run `49113938816`:** SUCCESS in ~16 min. New
  `root-index.sqlite`: 51,650,560 bytes, built-from `9d7ce0099f3`,
  `meta.format_version=1`, `meta.source_commit=9d7ce0099f3`,
  `meta.content_hash=71578f8337e4cca0fb237f9b41497fbf5ff654afd9cf704a55b793503c7a7266`,
  `PRAGMA user_version=1`, 5,184 `cov_test` rows, 27,975 `class_refs`. The
  previous legacy artifact was 18,579,456 bytes with 5,857 tests / 14,857 refs.
- **Consumer:** `affected.sh` on a `HEAD~5..HEAD` diff with the new artifact
  exits 0, sets no `force_full`, and produces a valid UT selection.
  `impacted --file ItemServiceImpl.java` exits 0 with 4,512 tests.
- **Tooling checks:** PR #24 SUCCESS in 2m9s (scheduler JUnit + shell harness +
  workflow YAML); PR #25 SUCCESS in 3m21s.
- **Test Affected (PR), full-reactor fallback:** run `49114358378` (PR #25,
  branch `task/actions-probe`) COMPLETED WITH FAILURE at 13:59:11 after 40:59
  min: it downloaded the legacy baseline `37292277650`, hit "unsupported index
  format", forced the full reactor, and had 2 test failures
  (`SubmissionFormsControllerIT.preferLanguageTest`,
  `VersionRestRepositoryIT.deleteVersionTest`). Only runs `49113994373` and
  `49114532560` were cancelled.
- **Test Affected (PR), selective UT:** PR #26 (throwaway, base
  `task/test-class-graph-phase0` at `9d7ce0099f3`, head `344eb81eb9f`), run
  `49119540425`: SUCCESS in 4m31s over 31 reactor modules. Selective UT-only
  arm for `CollectionAdministratorsRequestItemStrategyTest`, IT empty, no
  fallback arm (baseline found, no blast, no `force_full`, no touched-module).
  Baseline `49113938816` accepted with provenance "built from 9d7ce..."; 1
  test executed, 0 failures, 2.9s; report
  `TEST-org.dspace.app.requestitem.CollectionAdministratorsRequestItemStrategyTest.xml`;
  S3/S4 passed; ut-fqcn exact. PR closed unmerged; branch and worktree
  deleted.
- **Test Affected (PR), selective IT:** PR #29, run `49122750106`: SUCCESS in
  4m53s, 1 IT selected, 2 tests green, no fallback. Format-v1 baseline pickup
  is now verified for both selective paths; full-suite fallback and merge-patch
  remain unverified (MF-11).
- **Gate integrity:** the real step, run locally against PR #24, exits 1 and
  prints `::error::This PR modifies the test pipeline / gate itself` plus 71
  protected paths; those match the PR files API exactly (filename +
  previous_filename). For hours every `pull_request_target` workflow
  startup-failed with **0 jobs** in this repo (Gate integrity and Check for
  merge conflicts), while `pull_request` workflows ran; a minimal
  push-triggered probe workflow succeeded. After a user intervention the
  `pull_request_target` workflows resumed on 2026-12-13; the cause was not
  determined (MF-13). PR #33 (non-protected) then passed and PR #34 (touching
  `tools/`) failed with the gate error.
- **Ruleset `23280515` "Require pipeline gate check":** requires status checks
  `gate-integrity` and `affected-tests`, plus a `pull_request` rule: 1 approval,
  code-owner review, stale review dismissal on push, thread resolution. Bypass:
  repository admin role, `bypass_mode: always` (MF-14 fixed externally).
- **Cleanup:** all throwaway PRs (#24, #25, #26, #29, #33, #34, #35) were
  closed unmerged and their branches deleted; base ref `throwaway/base-3faa5f1`
  deleted. The two probe commits `5a98b153c6f`, `dcb5cb773fe` were dropped
  locally and remain on the remote until a force push.

## Next actions (top 5)

1. Wire `MavenTestRunner` into `affected.sh`/the CI gate so the per-class
   verdicts replace the group exit code (MF-09 residual), then integrate
   `WorkerPool`/`ResourceLockManager` into `SpeculativeScheduler`/`WaveExecutor`
   (M4).
2. Publish the M5 metrics report (all 13 SPEC §11 metrics are already
   computed) and run a first replay over `CorpusManifest` entries to measure
   recall and the selection ratio (M5, M0 recall baseline).
3. Exercise the remaining PR-gate paths with the v1 baseline: full-suite
   fallback and merge-patch (MF-11; selective UT is verified by PR #26 and
   selective IT by PR #29).
4. Enable `TEST_GRAPH_PLAN` on a probe PR and audit the uploaded plan against
   the legacy selection (M6); keep the default off until then.
5. Close the M0 gate items (packaging decision, savings target) and force-push
   the branch to drop the two throwaway probe commits from the remote.

## Blockers and open risks

- M2, M4 and M5 are in-tree only: the scheduler's per-class verdicts, the
  worker pool/resource locks and the metrics primitives are not integrated, so
  CI behavior is unchanged (MF-09 residual, STATUS milestones above).
- `pull_request_target` startup resumed on 2026-12-13 after a user
  intervention, but the cause is unknown, so a recurrence cannot be excluded
  (MF-13, fixed externally with cause undetermined).
- Ruleset `23280515` now requires 1 approval and code-owner review, but
  repository admins can bypass with `bypass_mode: always`; with a single owner
  this is the remaining S1 enforcement gap (MF-14 residual).
- PR-gate pickup of the format-v1 baseline is verified for the selective UT and
  IT paths; full-suite fallback and merge-patch remain unverified (MF-11).
- M0 gate open while M1-M6 code is delivered (MF-05).
