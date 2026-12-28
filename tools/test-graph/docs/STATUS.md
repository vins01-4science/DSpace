# Test-Graph Status

- **Date:** 2026-12-14
- **Branch:** `task/test-class-graph-phase0` (tracks
  `vins-fork/task/test-class-graph-phase0`)
- **Tip:** the six workstreams of the 2026-12-14 parallel TDD batch are merged on top of `e525600a664` (MF-20, MF-10, M4 resources, M3/M6 CI hardening, M1 L105 module identity, M5 corpus), plus this docs pass. Nothing was pushed in the batch; the remote `vins-fork` tip was `3e99084eac7` at its start. The GitHub evidence sections below were measured at the `9d7ce0099f3`/`1a790baa8c6` snapshot or later runs cited inline.
- **Working tree:** clean except the untracked local notes `A2-REFERENCES.md`, `ROUND3-ADVERSARIAL-REVIEW.md`, `ROUND4-FIX-PLAN.md` at the root (user work; do not delete).
- **Latest baseline artifact:** format-v1 `impact-index` from run `49113938816`
  (SUCCESS, ~16 min, tip `9d7ce0099f3`): `root-index.sqlite` 51,650,560 bytes,
  `meta.format_version=1`, `PRAGMA user_version=1`, 5,184 tests, 27,975 class
  refs. The previous legacy artifact (run `37292277650`, 18,579,456 bytes,
  5,857 tests, 14,857 refs, no `meta.format_version`) is kept in
  `BASELINE.md` §7 for comparison.

## Milestones

| Milestone | Status | Verified state and what is missing (2026-12-14) |
| --- | --- | --- |
| M0 Baseline | **PARTIAL** | `BASELINE.md` §§1-9; inspections done. **Missing:** CI timings, analysis-vs-bootstrap measurement, recall/selection-ratio baseline, packaging decision record, savings target/go-no-go (`PLAN.md` M0 L68-L72; MF-05). M1-M6 shipped while the gate is open. |
| M1 Execution plan model | **PARTIAL** | Plan model, serializer, validator, builder and `PlanCommand` (29 tests) delivered. `TestGraph` now carries module identity in an additive `test_modules` table (format stays 1) and `PlanCommand --selection-graph` consumes it, with a sidecar fallback for moduleless rows. **Missing:** the packaging model decided in M0 (L104); the workflow still groups with `find` until it is wired to the new selection path. |
| M2 Speculative scheduler | **PARTIAL** | `SpeculativeScheduler`, `WaveExecutor` (pool-dispatch overloads with independent UT/IT capacities), `CandidateMerger`, `MavenTestRunner`/`MavenRunnerAdapter` + tests; MF-09 is fixed in the scheduler (per-class verdicts, purge, confinement, 64 MB cap); MF-10 is fixed (Errors propagate in both paths, interruptible drain lock, deterministic tests). **Missing:** fast/deep selection and asynchronous analysis orchestration (L179-L182). It now has a production caller through `ExecuteCommand` (pool-capable dispatch). |
| M3 Historical intelligence | **PARTIAL** | `TestHistoryRepository` (separate SQLite, versioned schema, 22 tests), `FlakyTestAnalyzer`, `RiskScorer`, `PriorityCalculator` (SPEC §5.3 `Risk/max(duration,min)`), `RiskEnrichmentStage`, `RetentionPolicy`; the scheduler ranks each wave by priority and deprioritizes flaky tests without ever excluding them; `ExecuteCommand --history/--retention` is the production caller, records each run's verdicts and the CI plan path now downloads, passes and re-uploads the history artifact (MF-19). **Missing:** per-testcase durations (durations are per Maven group); the service-criticality data source is undecided. |
| M4 Parallel/resource-aware | **PARTIAL** | `WorkerPool`, `ModuleExecutionGroup`, `ResourceDescriptor`, `ResourceLockManager`, `DSpaceIntegrationResourceResolver` (production), `ReportAggregator` + tests; `WaveExecutor` pool-dispatch overloads validate wave capacity up front and inject locks/resolver; `ExecuteCommand` exposes `--workers/--it-workers`, uses the pool with locks when set and validates the UT/IT split before running; mixed UT+IT groups of one module serialize on its `target/`. The IT-collision suite and the reproducibility test (same plan, parallel vs sequential, byte-identical results) are in place. **Missing:** a live parallel CI run (in-process proof only), `-T`, per-group workspaces (isolation is by locking). |
| M5 Metrics/shadow/replay | **PARTIAL** | All 13 SPEC §11 metrics computed, `RecallStatistics`, `ShadowComparison`, `CorpusManifest`, `ReplayHarness`, `ShadowReportCommand`, `VALIDATION-PROTOCOL.md`, `.github/workflows/shadow-validation.yml` (10% sample, 20 runs/month cap, 360-min timeout, fail-open) + tests; MF-20 is fixed (`workflow_run` on Test Affected completion, budget by published report). One live shadow replay ran on 2026-12-14 and the corpus manifest is registered (410 entries, protocol DEVIATION labelled: strict derivation gives 284 < 300 floor). **Missing:** replay over the corpus, measured recall and the M5 DoD (0 unexplained FN, 99% Clopper-Pearson bound). |
| M6 CI rollout | **PARTIAL** | `TEST_GRAPH_PLAN` (default `false`), plan generation + artifact upload, AC01/AC02 probes, and the plan consumer: `ExecuteCommand` executes the plan through `WaveExecutor` + `MavenTestRunner`, writes results/metrics JSON atomically and uploads them; the plan path implements the all-runs-execute failure policy (commits `9ca8ab778e8`, `c2bfde9893d`, `c8bbfabe8f0`). Provenance: diff base is the index `built-from` when verifiable (unioned with the PR base), with loud fallbacks (`21632a5dba0`). Plan/execute/history steps have step-level timeouts, a per-PR concurrency group, and a cancellation/retry test (L417/L418); test history persists across runs. **Missing:** live enablement/verification, merge-patch and full-suite fallback pickup with a v1 baseline (MF-11), artifact source/branch provenance validation (L409); the legacy arms still run. |

## Remaining work vs PLAN/SPEC (2026-12-14)

Ranked from the verified SPEC and PLAN gap analyses (2026-12-14); row-level
mapping in `TRACEABILITY.md` §5-§6, findings in `OPEN-FINDINGS.md`.

1. **M0 gate is open.** No analysis-vs-bootstrap report, recall baseline,
   packaging decision or savings target; M1-M6 shipped anyway (PLAN M0 L68-L72,
   DoD L92; MF-05).
2. **Shadow validation is not measured yet.** The replay harness, the shadow
   report CLI and `shadow-validation.yml` exist, the trigger race is fixed and
   the corpus is registered (410 entries, protocol DEVIATION labelled), but no
   replay over that corpus has been executed, no recall bound is published,
   and the M5 DoD (0 unexplained FN, 99% Clopper-Pearson bound) is unproven
   (SPEC §11-SHADOW/CORPUS/GATE, AC10; PLAN M5 L346-L351). The protocol
   deviation needs a user ratification.
3. **Resource-aware execution is proven in-process only.** Shared IT
   resources are modelled by `DSpaceIntegrationResourceResolver`, the plan
   consumer injects locks with `--workers/--it-workers`, and the collision and
   reproducibility suites exist; a live parallel CI run (isolated `target/`
   dirs, `-T`) is still missing (PLAN M4 L304, L329; AC08).
4. **Database migrations are mapped conservatively.** `.sql` now forces the
   full reactor with an explicit reason (user decision 2026-12-14; SPEC §8;
   MF-03 fixed). No precise migration-to-test mapping exists.
5. **The plan path is not live-verified.** `TEST_GRAPH_PLAN` is default-off and
   has never run on a real PR; metrics are published only in that path, with
   group-level Maven-process durations rather than per-test durations; M2 fast/
   deep selection and asynchronous analysis orchestration are still missing
   (PLAN M2 L179-L182; MF-02 residual, MF-15).
6. **Merge-patch and full-suite fallback pickup with a format-v1 baseline are
   unverified** (the selective UT/IT paths are verified; MF-11).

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
- **Plan execution (M6):** `ExecuteCommand` consumes the serialized plan,
  executes every wave through `WaveExecutor`/`MavenTestRunner` even after a
  failure, requires `--universe`, caps the plan at 64 MB, writes
  `execution-results.json`/`execution-metrics.json` atomically, and is wired
  into `test-affected.yml` behind `TEST_GRAPH_PLAN` with artifact uploads.
- **M4 integration:** `WaveExecutor` has pool-dispatch overloads with
  independent UT/IT capacities, rejects an under-capacity wave up front,
  injects `ResourceLockManager`/`ResourceResolver`, aggregates
  Surefire/Failsafe reports with `ReportAggregator` over the shared
  `TestReportLocator`, and records the Maven-process duration. `ExecuteCommand`
  exposes `--workers/--it-workers`: with workers it dispatches through the pool
  with locks and the production resolver, without them it keeps the sequential
  dispatch. The scheduler keeps its drain lock deliberately (documented
  rationale) and the drain lock is now interruptible.
- **M3 scheduling:** `PriorityCalculator` implements SPEC §5.3
  `Risk/max(duration,min)`; `RiskEnrichmentStage` ranks each wave (flaky last,
  never excluded); `RetentionPolicy` prunes history; `ExecuteCommand --history`
  records each run's verdicts, and the workflow now persists that store across
  runs (download, pass, upload).
- **M5 shadow/replay:** `ReplayHarness` (corpus replay, rerun-based flaky
  classification, Clopper-Pearson bound, `boundMet` vs `publicationEligible`),
  `ShadowReportCommand`, `.github/workflows/shadow-validation.yml` (10% sample,
  20 runs/month cap, 360-min timeout, fail-open, artifact only).
- **Merge-patch decoupling (MF-04):** index Validate/Record/Upload no longer
  depend on the affected-test outcome; a final step fails the run afterwards.
  `run-merge-patch-checks.sh` probes it and runs in `tooling-checks.yml`.

## Validation (last results, 2026-12-14)

| Command | Result |
| --- | --- |
| `mvn -f tools/test-graph/pom.xml test` | 578 tests, 0 failures, 0 errors, 0 skipped (merged tree, 2026-12-14) |
| `bash tools/test-graph/tests/run-index-checks.sh` | 167 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-spring-annotation-checks.sh` | 8 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-module-identity-checks.sh` | 41 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-plan-ci-checks.sh` | 51 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-shadow-workflow-checks.sh` | 57 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-local-checks.sh` | ALL LOCAL CHECKS PASSED (359 PASS lines, 0 FAIL, 0 SKIP, exit 0; merged tree, 2026-12-14) |
| `bash tools/test-graph/tests/run-merge-patch-checks.sh` | merge-patch probe: all checks passed (exit 0, last run before this batch; `merge-patch.yml` unchanged) |

A concurrent run of the harnesses produced one transient `R2 affected.sh run
crashed` in an earlier pass; sequential runs pass (root cause not
investigated, so run them sequentially).

## GitHub validation

The 2026-12-13 entries are the historical snapshot; the 2026-12-14 block at the
end is the live validation of the rollout.

- **Actions:** had been disabled on the fork; re-enabled around 13:10 UTC on
  2026-12-13. Push and `pull_request` workflows run afterwards.
- **Push:** feature commits to `vins-fork/task/test-class-graph-phase0`,
  local tip `1a790baa8c6` at that time. The remote also carried two throwaway
  probe commits (`5a98b153c6f`, `dcb5cb773fe`), dropped locally and later
  force-pushed away (remote tip `b8e956af529`, 2026-12-13).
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
- **Cleanup:** all throwaway PRs (#24, #25, #26, #29, #33, #34, #35, #36) were
  closed unmerged and their branches deleted; base ref `throwaway/base-3faa5f1`
  deleted. The two probe commits `5a98b153c6f`, `dcb5cb773fe` were dropped and
  force-pushed away.

### Live validation (2026-12-14, PR #36, throwaway)

- **Trigger root cause:** the earlier `startup_failure`s came from the
  repository Actions policy `allowed_actions: local_only`; it is now
  `selected` with GitHub-owned actions plus the `docker/*` and third-party
  patterns the workflows use. Push and `pull_request` runs are created again.
- **Baseline rebuild:** the newest baseline was built from the dropped probe
  commit, so the provenance guard failed closed to the full suite (correct).
  `Impact Index (baseline)` run `49236255196` rebuilt the index from the
  current tip.
- **Plan generation (round 3, run `49238557339`):** 1 candidate
  (`dspace-api` / `CollectionAdministratorsRequestItemStrategyTest`, UNIT),
  `fallbackReason=NONE`, `indexVersion` = index content hash.
- **Plan consumer (round 3):** `ExecuteCommand` ran the candidate (DONE,
  exit 0, 5835 ms) and published `execution-results` + `execution-metrics`
  (totalTests 5267, selected 1, selectionPercentage 0.019%,
  mappingCoverage 1.9e-4 - the real index universe, not the selection).
- **Rollback (round 4, run `49239443796`):** with `TEST_GRAPH_PLAN=false` the
  plan steps are skipped, the legacy path is green and only `affected-tests`
  is published.
- **Shadow replay (run `49239263881`):** report artifact published; 1 replay
  entry; 2 full-suite failures classified flaky on rerun and excluded;
  0 unexplained; bound **not met** (0 counted failure events, corpus floor
  unmet) and publication correctly denied. The mechanism works; the 99%
  recall bound still needs the registered corpus.
- **Known race:** fixed on 2026-12-14 (MF-20): shadow validation now triggers on
  Test Affected completion (`workflow_run`); the manual `shadow` label path is
  kept for re-triggers.

## Round 2026-12-14 (parallel TDD batch, six workstreams)

Each workstream ran as implementer + independent reviewer in an isolated git
worktree, then was merged into `task/test-class-graph-phase0`.

| Workstream | Result | Key commits |
| --- | --- | --- |
| MF-20 shadow trigger | `workflow_run` on Test Affected completion, PR context from the payload/API, budget by published report, manual label path, probe `run-shadow-workflow-checks.sh` (57 assertions) | `eed5c210d4d`, `b5354569c90` |
| MF-10 concurrency | Errors propagate in sequential and pool paths, interruptible drain lock, deterministic latch-based tests, re-entrant drain test | `6330f597ca5`, `fe94d4aec4c` |
| M4 resources | production `DSpaceIntegrationResourceResolver`, `ExecuteCommand --workers/--it-workers` with locks, UT/IT target serialization, IT collision suite, parallel-vs-sequential reproducibility | `9aa3fe54f3c`, `cb332e79a87` |
| M3/M6 CI hardening | history downloaded/passed/recorded/uploaded, step timeouts, per-PR concurrency, cancellation/retry test, probe `run-plan-ci-checks.sh` (51 assertions) | `fa16b01720a`, `6ac877d4f0b`, `be2589de943`, `16528c5e220`, `3393082229f` |
| M1 L105 module identity | `test_modules` additive table at format 1, module-tagged output, `PlanCommand --selection-graph`, sidecar fallback, probe `run-module-identity-checks.sh` (41 assertions) | `60937aacb21`, `edcc20fcf51` |
| M5 corpus | `corpus-manifest.json` (410 entries) + deterministic `derive-corpus.py` + loading test; protocol DEVIATION labelled (strict derivation 284 < 300 floor, 138/410 entries not ancestors of the branch HEAD) | `2e458102147`, `587bc53e871` |

## Next actions (top 5)

1. Decide the corpus deviation: ratify a versioned protocol amendment, accept a
   strict 284-entry corpus below the floor, or re-register from current `main`
   (the manifest is labelled DEVIATION until then).
2. Run the shadow corpus replay and publish the recall report (M5 L346/L349-351;
   AC10; §13-QG4/5/7).
3. Close the M0 gate: packaging decision (Maven module vs single-file), savings
   target and go/no-go; CI timings are now in BASELINE §7 (M0 L68-L72; MF-05).
4. Wire the module-identity selection path into `test-affected.yml`
   (`--with-module` + `PlanCommand --selection-graph`, then drop the `find`
   grouping) and reconcile the AC02 probe; verify in a live plan run.
5. Verify merge-patch and full-suite fallback pickup with a format-v1 baseline
   on a throwaway PR (MF-11).

## Blockers and open risks

- The M0 gate is open (MF-05): no savings target/go-no-go and no packaging record.
- Recall is unmeasured (M5): the corpus is registered with a protocol deviation
  and no replay has run; the 99% lower bound is unknown, so selective-only must
  not be enabled.
- The plan consumer is default-off and its new history/resource paths are not
  live-verified (MF-15); only one live plan run exists (PR #36).
- Resource-aware execution is proven in-process only: no live parallel CI run
  with isolated `target/` dirs (M4 L304/L329; AC08).
- The PR gate diffs from the PR base (MF-16) and `gate-integrity` does not
  validate index provenance (MF-18): both affect how fresh and correct the
  index used for selection is.
- `pull_request_target` startup resumed on 2026-12-13 after a user
  intervention, but the cause is unknown, so a recurrence cannot be excluded
  (MF-13, fixed externally with cause undetermined).
- Ruleset `23280515` now requires 1 approval and code-owner review, but
  repository admins can bypass with `bypass_mode: always`; with a single owner
  this is the remaining S1 enforcement gap (MF-14 residual).
- PR-gate pickup of the format-v1 baseline is verified for the selective UT and
  IT paths; full-suite fallback and merge-patch remain unverified (MF-11).
