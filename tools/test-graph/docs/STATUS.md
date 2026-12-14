# Test-Graph Status

- **Date:** 2026-12-14
- **Branch:** `task/test-class-graph-phase0` (tracks
  `vins-fork/task/test-class-graph-phase0`)
- **Tip:** code tip `a25a9415455` (the M2-M6 feature branches and fixes
  merged on top of `1a790baa8c6`), plus documentation commits on top (HEAD).
  The branch was force-pushed to `vins-fork` on 2026-12-13, dropping the two
  throwaway probe commits `5a98b153c6f`, `dcb5cb773fe` from the remote. The
  GitHub evidence sections below were measured at the
  `9d7ce0099f3`/`1a790baa8c6` snapshot; no new GitHub run was made for this
  pass.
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

| Milestone | Status | Verified state and what is missing (2026-12-14) |
| --- | --- | --- |
| M0 Baseline | **PARTIAL** | `BASELINE.md` §§1-9; inspections done. **Missing:** CI timings, analysis-vs-bootstrap measurement, recall/selection-ratio baseline, packaging decision record, savings target/go-no-go (`PLAN.md` M0 L68-L72; MF-05). M1-M6 shipped while the gate is open. |
| M1 Execution plan model | **PARTIAL** | Plan model, serializer, validator, builder and `PlanCommand` (19 tests) delivered. **Missing:** the packaging model decided in M0 (L104); `TestGraph` consuming `(module, FQCN)` directly - `PlanCommand` reads the `affected.sh` CSV sidecars and the workflow re-derives modules with `find` (L105). |
| M2 Speculative scheduler | **PARTIAL** | `SpeculativeScheduler`, `WaveExecutor` (pool-dispatch overloads with independent UT/IT capacities), `CandidateMerger`, `MavenTestRunner`/`MavenRunnerAdapter` + tests; MF-09 is fixed in the scheduler (per-class verdicts, purge, confinement, 64 MB cap). **Missing:** fast/deep selection and asynchronous analysis orchestration (L179-L182). It now has a production caller through `ExecuteCommand` (M6, sequential dispatch). |
| M3 Historical intelligence | **PARTIAL** | `TestHistoryRepository` (separate SQLite, versioned schema, 22 tests), `FlakyTestAnalyzer`, `RiskScorer`, `PriorityCalculator` (now SPEC §5.3 `Risk/max(duration,min)`), `RiskEnrichmentStage`, `RetentionPolicy`; the scheduler ranks each wave by priority and deprioritizes flaky tests without ever excluding them; `ExecuteCommand --history/--retention` is the production caller. **Missing:** `test-affected.yml` does not pass `--history`; the service-criticality data source is undecided; history survival across the weekly index rebuild is not wired. |
| M4 Parallel/resource-aware | **PARTIAL** | `WorkerPool`, `ModuleExecutionGroup`, `ResourceDescriptor`, `ResourceLockManager`, `ResourceResolver`, `ReportAggregator` + tests; `WaveExecutor` has pool-dispatch overloads (validating wave capacity up front, optionally injecting locks/resolver) and aggregates Surefire/Failsafe reports through the shared `TestReportLocator`. **Missing:** shared IT resource identification (no production resolver), the IT collision DoD validation (L329), reproducibility under parallelism (L304), `-T`; `ExecuteCommand` uses the sequential dispatch (no pool config) and the scheduler keeps its drain lock deliberately (documented in the class javadoc, `9f09d0a8500`). |
| M5 Metrics/shadow/replay | **PARTIAL** | All 13 SPEC §11 metrics computed, `RecallStatistics`, `ShadowComparison`, `CorpusManifest`, `ReplayHarness`, `ShadowReportCommand`, `VALIDATION-PROTOCOL.md`, `.github/workflows/shadow-validation.yml` (10% sample, 20 runs/month cap, 360-min timeout, fail-open) + tests. **Missing:** a real corpus execution and measured recall, the M5 DoD (0 unexplained FN, 99% Clopper-Pearson bound). No live shadow run has been made. |
| M6 CI rollout | **PARTIAL** | `TEST_GRAPH_PLAN` (default `false`), plan generation + artifact upload, AC01/AC02 probes, and the plan consumer: `ExecuteCommand` executes the plan through `WaveExecutor` + `MavenTestRunner`, writes results/metrics JSON atomically and uploads them; the plan path implements the all-runs-execute failure policy (commits `9ca8ab778e8`, `c2bfde9893d`, `c8bbfabe8f0`). The provenance work landed: diff base is the index `built-from` when verifiable (unioned with the PR base), with loud fallbacks, and `gate-integrity`'s non-role is documented (`21632a5dba0`). **Missing:** live enablement/verification, cancellation/retry validation (L418); the legacy arms still run. |

## Remaining work vs PLAN/SPEC (2026-12-14)

Ranked from the verified SPEC and PLAN gap analyses (2026-12-14); row-level
mapping in `TRACEABILITY.md` §5-§6, findings in `OPEN-FINDINGS.md`.

1. **M0 gate is open.** No analysis-vs-bootstrap report, recall baseline,
   packaging decision or savings target; M1-M6 shipped anyway (PLAN M0 L68-L72,
   DoD L92; MF-05).
2. **Shadow validation is not measured.** The replay harness, the shadow
   report CLI and `shadow-validation.yml` exist, but no corpus has been
   executed, no recall bound is published, and the M5 DoD (0 unexplained FN,
   99% Clopper-Pearson bound) is unproven (SPEC §11-SHADOW/CORPUS/GATE, AC10;
   PLAN M5 L346-L351).
3. **Shared IT resources are not identified and IT collisions are not
   validated.** `ResourceResolver` has no production implementation, the plan
   consumer injects no resource locks, and the M4 DoD (L329) has no validation
   suite (PLAN M4 L298, L304, L329; AC08).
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
  optionally injects `ResourceLockManager`/`ResourceResolver`, aggregates
  Surefire/Failsafe reports with `ReportAggregator` over the shared
  `TestReportLocator`, and records the Maven-process duration. `ExecuteCommand`
  uses the sequential dispatch (no pool config). The scheduler keeps its drain
  lock deliberately (documented rationale).
- **M3 scheduling:** `PriorityCalculator` implements SPEC §5.3
  `Risk/max(duration,min)`; `RiskEnrichmentStage` ranks each wave (flaky last,
  never excluded); `RetentionPolicy` prunes history; `ExecuteCommand --history`
  is the production caller (not yet passed by the workflow).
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
| `mvn -f tools/test-graph/pom.xml test` | 525 tests, 0 failures, 0 errors, 0 skipped (39 test classes; run on the merged tree in this pass) |
| `bash tools/test-graph/tests/run-index-checks.sh` | 167 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-spring-annotation-checks.sh` | 8 passed, 0 failed (run inside the full harness below) |
| `bash tools/test-graph/tests/run-local-checks.sh` | ALL LOCAL CHECKS PASSED (207 PASS lines, 0 FAIL, exit 0; run on the merged tree in this pass) |
| `bash tools/test-graph/tests/run-merge-patch-checks.sh` | merge-patch probe: all checks passed (exit 0) |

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
- **Known race:** shadow validation on `synchronize` starts before the
  selective artifacts exist and measures nothing unless re-triggered (MF-20).

## Next actions (top 5)

1. Run the shadow corpus and publish the recall report: execute `ReplayHarness`
   over `CorpusManifest` entries, then compare against the M0 baseline
   (M5 L346/L349-L351; AC10; §13-QG4/5/7).
2. Keep the live plan path audited and pass `--history` to the plan consumer
   (M6 L408; M3 L252; MF-15/MF-19): the plan path, its metrics and the rollback
   were live-validated on 2026-12-14 (PR #36).
3. Close the M0 gate: record the remaining timings, the analysis-vs-bootstrap
   measurement, the packaging decision record and the savings target; use the
   replay baseline for recall (M0 L68-L72; MF-05).
4. Identify shared IT resources, inject a production `ResourceResolver`/locks
   and add an IT collision validation suite (M4 L298/L304/L329; AC08).
5. Verify merge-patch and full-suite fallback pickup with a format-v1
   baseline on a throwaway PR (MF-11).

## Blockers and open risks

- The M0 gate is open (MF-05): there is no baseline against which "no worse" can
  be claimed, and the PLAN says M1 must not start.
- Recall is unmeasured (M5): no corpus has run, so the 99% lower bound is
  unknown; selective-only must not be enabled.
- The plan consumer is in tree but default-off and never exercised on a real PR
  (MF-15): its metrics/gate behavior is not live-verified.
- Shared IT resources are not identified and no IT collision suite exists
  (M4 DoD L329), so AC08 is unproven even though the lock primitives are
  integrated in `WaveExecutor`.
- The PR gate diffs from the PR base (MF-16) and `gate-integrity` does not
  validate index provenance (MF-18): both affect how fresh and correct the
  index used for selection is. The provenance fix is not in this tree.
- `pull_request_target` startup resumed on 2026-12-13 after a user
  intervention, but the cause is unknown, so a recurrence cannot be excluded
  (MF-13, fixed externally with cause undetermined).
- Ruleset `23280515` now requires 1 approval and code-owner review, but
  repository admins can bypass with `bypass_mode: always`; with a single owner
  this is the remaining S1 enforcement gap (MF-14 residual).
- PR-gate pickup of the format-v1 baseline is verified for the selective UT and
  IT paths; full-suite fallback and merge-patch remain unverified (MF-11).
