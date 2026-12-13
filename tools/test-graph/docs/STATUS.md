# Test-Graph Status

- **Date:** 2026-12-13
- **Branch:** `task/test-class-graph-phase0` (tracks
  `vins-fork/task/test-class-graph-phase0`)
- **Tip:** `1a790baa8c6` locally. The two throwaway probe commits
  `5a98b153c6f`, `dcb5cb773fe` were dropped locally; the remote still has them
  until a force push.
- **Pushed commits above `3faa5f1e7b5`:** `94e1d99de69`, `d782581f650`,
  `3652bda4444`, `9e7c6613c15`, `9d7ce0099f3`, `1a790baa8c6` (the remote also
  carries the two throwaway probes on top).
- **Working tree:** clean after this docs commit; untracked local notes:
  `A2-REFERENCES.md`, `ROUND3-ADVERSARIAL-REVIEW.md`, `ROUND4-FIX-PLAN.md` at the
  root and `tools/test-graph/docs/HANDOFF.md`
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

## GitHub validation (2026-12-13)

- **Actions:** had been disabled on the fork; re-enabled around 13:10 UTC on
  2026-12-13. Push and `pull_request` workflows run afterwards.
- **Push:** feature commits to `vins-fork/task/test-class-graph-phase0`,
  local tip `1a790baa8c6`. The remote also carried two throwaway probe commits
  (`5a98b153c6f`, `dcb5cb773fe`), dropped locally and pending a force push.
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

1. Parse Surefire/Failsafe reports per class in `WaveExecutor` and fail a
   selected-but-absent class instead of trusting the group exit code (MF-09,
   top development item).
2. Build the M5 shadow mode, metrics report and replay harness to measure
   recall and the selection ratio (M5, M0 recall baseline).
3. Exercise the remaining PR-gate paths with the v1 baseline: full-suite
   fallback and merge-patch (MF-11; selective UT is verified by PR #26 and
   selective IT by PR #29).
4. Wire the plan into `test-affected.yml` behind a default-off flag with
   rollback, and add the AC01 compatibility test (M6, MF-06); close the M0 gate
   items (packaging decision, savings target) as they land.
5. Force-push the branch to drop the two throwaway probe commits from the
   remote (already dropped locally).

## Blockers and open risks

- `pull_request_target` startup resumed on 2026-12-13 after a user
  intervention, but the cause is unknown, so a recurrence cannot be excluded
  (MF-13, fixed externally with cause undetermined).
- Ruleset `23280515` now requires 1 approval and code-owner review, but
  repository admins can bypass with `bypass_mode: always`; with a single owner
  this is the remaining S1 enforcement gap (MF-14 residual).
- PR-gate pickup of the format-v1 baseline is verified for the selective UT and
  IT paths; full-suite fallback and merge-patch remain unverified (MF-11).
- M0 gate open while M1-M3 are delivered (MF-05).
- M2 group verdict can report a false green until reports are parsed per class
  (MF-09).
