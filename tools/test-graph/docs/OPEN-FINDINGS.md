# Open Findings Register

- **Repository:** DSpace/DSpace as configured by the `DSpace` remote (the
  checkout also has `origin` = 4Science/DSpace and `vins-fork` =
  vins01-4science/DSpace). The branch tracks
  `vins-fork/task/test-class-graph-phase0`.
- **Branch:** `task/test-class-graph-phase0`.
- **Re-verified at:** HEAD `a25a9415455` (2026-12-14), which merges the
  M2-M6 feature branches and fixes on top of `1a790baa8c6`, plus the
  `impact-index` artifacts from runs `37292277650` (legacy) and `49113938816`
  (format v1) where explicitly marked. The GitHub-run evidence was collected
  at the `9d7ce0099f3` snapshot; no new GitHub run was made for this pass.
- **Sources deduplicated:** `ROUND3-ADVERSARIAL-REVIEW.md` (S1–S14),
  `ROUND4-FIX-PLAN.md` (S2/S5/S8/S3/S4, S1 deferred), an adversarial reading of
  `SPEC.md`, `PLAN.md`, `BASELINE.md` and the current workflows, the
  M1–M3 implementation (`tools/test-graph/pom.xml` + `src/`), and the
  GitHub Actions runs of 2026-12-13 plus ruleset `23280515`.
- **Warning:** both review documents are historical. Several findings they list
  as open are already fixed at this HEAD; statuses below are re-checked against
  the code, not copied from the reviews. Where a check cannot be run locally the
  row says `UNVERIFIED` and what is needed.

## Severity and status

| Severity | Meaning |
| --- | --- |
| **P0** | Blocker: false green or gate bypass. |
| **P1** | High: correctness/coverage gap that can under-select. |
| **P2** | Medium: hardening, traceability or documentation defect. |

Status values: `OPEN`, `FIXED`, `FIXED-IN-TREE` (code fixed, external setting
unverified), `UNVERIFIED`.

---

## Open findings

### MF-02 — P2: SPEC §11 metrics are not fully mapped into PLAN M5

- **Evidence (2026-12-13, at HEAD `e28495bc508`):** the M5 primitives now cover
  the whole SPEC §11 list. `MetricsReport` carries `totalTests`,
  `selectedTests`, `executedTests`, `skippedTests`, `executionDuration`,
  `firstFeedbackDuration`, `fallbackRate`, `mappingCoverage`, `precision`,
  `recall`, `selectionPercentage`, `averageTestDuration` and
  `regressionEscapeRate`, and `MetricsCollector.collect` computes all of them
  (including `selectionPercentage = 100 * selected / universe` and
  `averageTestDuration = executionDuration / executedTests`); tests:
  `MetricsCollectorTest`, `MetricsReportTest`. `PLAN.md` M5's "Required
  metrics" code block was not edited (it still omits average test duration and
  regression escape rate), but its task lines cover the selection ratio and
  recall bound.
- **Residual (2026-12-14):** the metrics JSON is now written and published by
  the flag-gated plan consumer (`ExecuteCommand --metrics` →
  `execution-metrics.json`, uploaded with the results as the
  `execution-results` artifact in `test-affected.yml:553-567`; the flag
  defaults to `'false'`, `:45`). `MavenTestRunner` records the duration of the
  Maven process and attaches it to every identity of the group
  (`MavenTestRunner.java:80-85`), so durations are real but group-level, not
  per test. No live run has produced a metrics artifact yet.
- **Owner milestone:** M5.
- **Status:** **FIXED** in the M5 implementation (2026-12-13); publication is
  flag-gated (2026-12-14). See `TRACEABILITY.md` §2.

### MF-03 — P2: Database migrations have no impact mapping

- **Evidence:** `.sql` is unclassified by `affected.sh` (only Java, cfg/
  properties/yml/yaml, Spring XML and other XML are routed). The gate falls back
  to touched-module suites or the full reactor (`test-affected.yml` fallback
  arms `:232-290`; `merge-patch.yml:350-356`). 148 `.sql` files
  under `dspace-api`. No PLAN task covers them.
- **Owner milestone:** M1 (currently unassigned in PLAN).
- **Resolution (2026-12-14, user decision):** any changed `.sql` file now forces the
  full reactor. `affected.sh` classifies `*.sql` (case-insensitive) and appends a
  reason per file to the `force_full` marker; the workflow arms consume it. The
  local harness covers a `.sql`-only diff, a mixed diff, the `UP.SQL` case and
  the consumer arm. This is a conservative mapping, not a precise one (a
  migration still cannot name the tests that exercise the schema).
- **Status:** **FIXED** (2026-12-14). Residual: full-suite cost on migration PRs.

### MF-04 — P2: merge-patch header comment contradicts the code and SPEC §10

- **Evidence (original):** `merge-patch.yml:18-20` said affected-test failures
  are "coverage loss, not merge blockers", but every affected-test run exited 1
  on failure (`merge-patch.yml:330,341,346,356`), so the built-from update
  (`:509`) and artifact upload (`:511-518`) were skipped. SPEC §10 requires
  index maintenance to stay separate from functional test success.
- **Resolution in tree (2026-12-14, commits `582b08edcd8` + `6bc82e7052c`):**
  Validate/Record/Upload are gated only on `steps.merge.outputs.index_ok ==
  'true'` (`merge-patch.yml:531-546`); the affected-test outcome is enforced by
  a final `Fail on affected-test failures` step *after* publication
  (`merge-patch.yml:548-556`). The baseline download in `test-affected.yml`
  selects the newest run by artifact presence, not run conclusion, so a
  failed-but-published baseline is consumable (`test-affected.yml:65-101`).
  `tools/test-graph/tests/run-merge-patch-checks.sh` probes the decoupling
  (all checks passed 2026-12-14) and runs in `tooling-checks.yml:66`.
- **Owner milestone:** M6 (workflow ownership).
- **Status:** **FIXED** (2026-12-14).

### MF-05 — P2: M0 gate is still open while M1–M6 are delivered

- **Evidence (updated at `e28495bc508`):** the scheduler/plan code is now M1–M6
  (`tools/test-graph/src/main/java/org/dspace/testgraph/scheduler/`, 55 main
  files, 525 JUnit tests green), but `BASELINE.md` §9 still has open M0 items
  (CI timings, analysis-vs-bootstrap, recall baseline, packaging decision,
  savings target) and `PLAN.md` M0 says M1 must not start until they are
  closed. No packaging decision record exists in `docs/`. The M0 inspection
  checkboxes are updated; the gate items remain `[ ]`.
- **Owner milestone:** M0/M1.
- **Status:** OPEN. Either the M0 items need closing/updating or the M1–M6 work
  needs a documented exception. Re-verified 2026-12-13: PLAN M0 L68-L72 are all
  still `[ ]` (see `TRACEABILITY.md` §6).

### MF-06 — P2: AC01 has no explicit compatibility test

- **Evidence (original):** SPEC §12 AC01 requires existing workflows to keep
  working without the scheduler. There was no regression that runs the legacy
  path with the feature flag off; only the continued existence of the workflows
  was evidence. PLAN M6 covers the flag but listed no AC01 test.
- **Resolution (2026-12-13, at `e28495bc508`):** `run-local-checks.sh` now has
  an `ac01()` probe that extracts the legacy decision body from
  `test-affected.yml` and proves, in a git fixture with a stub `mvn`:
  - the legacy body never references `TEST_GRAPH_PLAN`/`execution-plan`/
    `PlanCommand`, and every legacy arm (no baseline, blast radius,
    force-full marker, UT+IT, UT, IT, docs-only, unclassified, touched module)
    still issues the same full Maven invocation;
  - `affected.sh` keeps its four-file output contract
    (`ut.csv`/`it.csv`/`ut-fqcn.csv`/`it-fqcn.csv`, empty files on an empty
    selection);
  - exactly two steps reference `TEST_GRAPH_PLAN`, both are the plan steps,
    both are `continue-on-error`, and the flag defaults to `'false'`.
  It passes in `bash tools/test-graph/tests/run-local-checks.sh` (205 PASS,
  exit 0, 2026-12-14). A companion `ac02()` probe pins the plan step's index
  provenance, fallback mapping and module attribution.
- **Residual:** the probe checks the workflow body statically/fixture-wise; it
  is not a live flag-off CI run.
- **Owner milestone:** M6.
- **Status:** **FIXED** (probe, 2026-12-13).

### MF-09 — P1: M2 group verdict can report a false green

- **Original evidence:** `WaveExecutor` ran one Maven command per `(module, test
  type)` group and projected the command verdict onto every identity of the
  group. `MavenRunnerAdapter` passes
  `-Dsurefire.failIfNoSpecifiedTests=false` and
  `-Dfailsafe.failIfNoSpecifiedTests=false`, so a renamed or never-run selected
  class still exits 0. With a real runner that maps exit 0 to `DONE`, every
  member of the group would be reported `DONE` even though the class never
  executed (the ROUND3 S4 class of false green).
- **Why it matters:** a false green hides a test that no longer exists or that
  the filter did not match, which is exactly the case selective execution must
  not mask.
- **Resolution in tree (M2, commits `fe42d907e40` + `59085917663`, at
  `e28495bc508`):**
  - `TestExecutionTask` carries the full group membership
    (`List<TestIdentity> identities`) plus the `TestType`; `TestRunner.run`
    returns `List<TestExecutionResult>` with one verdict per identity.
  - `MavenTestRunner` is a real `ProcessBuilder` runner (injectable
    `ProcessRunner`, configurable project root). Per selected identity it reads
    `TEST-<fqcn>.xml` from the Surefire (UT) or Failsafe (IT) report directory:
    report present → `DONE`/`FAILED`/`SKIPPED` from the report;
    missing/malformed/unreadable → `FAILED`; `tests=0` → `FAILED`; a non-zero
    Maven exit can only turn a result into `FAILED`, never upgrade one. It
    purges stale `TEST-*.xml` before the run (a purge failure is fail-loud),
    confines module and report paths to the project root, and caps a report at
    64 MB.
  - `WaveExecutor` merges duplicate verdicts by `ExecutionState` precedence
    (`FAILED` > `SKIPPED` > `DONE` > `RUNNING` > `PENDING`), so a failure is
    never masked by an earlier `DONE`.
  - Tests: `MavenTestRunnerTest` (e.g.
    `missingReportForOneGroupMemberIsFailedEvenWhenMavenExitsZero`,
    `staleReportFromAPreviousRunIsPurgedAndCannotTurnTheClassGreen`,
    `oversizedReportIsFailedWithoutParsingIt`,
    `moduleEscapingTheProjectRootIsRejectedBeforePurging`),
    `WaveExecutorTest`, `TestExecutionTaskTest`.
- **Residual (2026-12-14):** the plan consumer is now wired into
  `test-affected.yml` behind the default-off `TEST_GRAPH_PLAN` (MF-15), but the
  legacy gate keeps its own per-FQCN report assertion (`test-affected.yml` S4
  block) and no live PR has run the plan path, so the PR gate's false-green
  protection is unchanged by this fix.
- **Owner milestone:** M2 (execution).
- **Status:** **FIXED-IN-TREE** (scheduler, 2026-12-13). Residual: the plan
  consumer is flag-gated and not live-verified (2026-12-14).

### MF-10 — P2: M2 concurrency/robustness residuals

- **Evidence (re-checked at `a25a9415455`, 2026-12-14):**

  | Item | Evidence | Status |
  | --- | --- | --- |
  | Re-entrant drain | `drain()` detects the draining thread and returns an empty list (`SpeculativeScheduler.java:170-185`); no dedicated test. The drain lock is deliberately kept instead of the pool (M4 decision documented in the class javadoc, commit `9f09d0a8500`). | OPEN (untested) |
  | Null dispatcher result | A null dispatch result becomes an empty list and every missing identity is marked FAILED (`SpeculativeScheduler.java:379-385`); tested (`SpeculativeSchedulerTest.java:250`). | FIXED (covered) |
  | Timing-based concurrency test | `concurrentDrainsAreSerializedToASingleGroupAtATime` waits 300 ms and asserts the second drain did not start (`SpeculativeSchedulerTest.java:304,341`); flaky under load and only proves a 300 ms window. | OPEN |
  | `Throwable` converts VM errors | `catch (Throwable)` in `WaveExecutor.java:367` and `SpeculativeScheduler.java:384` turns `OutOfMemoryError`/`StackOverflowError` into FAILED results; a test pins the behavior with an `AssertionError` (`WaveExecutorTest.java:189`). | OPEN (design) |
  | Uninterruptible lock | `drainLock.lock()` (`SpeculativeScheduler.java:171`) cannot be interrupted while waiting. | OPEN |

- **Why it matters:** a VM error is masked as an ordinary test failure, and a
  drain waiting on the lock cannot react to cancellation.
- **Owner milestone:** M2. The M4 `ResourceLockManager` has interruptible
  acquisition, timeouts and inversion detection of its own and `WaveExecutor`
  now injects it optionally, but `SpeculativeScheduler` does not use it, so it
  does not change these residuals.
- **Resolution in tree (2026-12-14, branch `ws/mf10`, commits `6330f597ca5`,
  `fe94d4aec4c`):** `WaveExecutor` and `SpeculativeScheduler` rethrow `Error`
  instead of recording it as FAILED (sequential and pool paths, with the
  `ExecutionException`/`CompletionException` chain unwrapped); `drainLock`
  uses `lockInterruptibly()` and restores the interrupt flag; the 300 ms
  timing test is replaced by a latch-based parked-state test; a re-entrant
  drain test was added. Residual: an `Error` leaves the dispatched group
  `RUNNING` (documented, unrecoverable by contract) and a pending interrupt
  can be lost when an `Error` is rethrown (low severity).
- **Status:** **FIXED-IN-TREE** (2026-12-14), reviewed APPROVE.

### MF-11 — P2: format-v1 baseline pickup is verified for the selective UT and IT paths

- **Evidence (measured from the artifacts, 2026-12-13):**
  - *Legacy*: run `37292277650` (`Impact Index (baseline)`,
    vins01-4science/DSpace, head `3faa5f1e7b5`, success). `root-index.sqlite`
    18,579,456 bytes; `PRAGMA user_version=0`; `meta` holds only
    `reflection_model=1`; 5,857 `cov_test` rows, 14,857 `class_refs`;
    `built-from.txt` `3faa5f1e7b587db6bf3074b52de4d172f049a0ae`. The new
    consumer rejects it with exit 3 (`TestGraph.java:2085-2095`) and
    `affected.sh` turns exit 3 into `force_full`.
  - *Format v1*: run `49113938816` (SUCCESS, ~16 min, tip `9d7ce0099f3`).
    `root-index.sqlite` 51,650,560 bytes; `PRAGMA user_version=1`;
    `meta.format_version=1`, `meta.source_commit=9d7ce0099f3`,
    `meta.content_hash=71578f8337e4cca0fb237f9b41497fbf5ff654afd9cf704a55b793503c7a7266`;
    5,184 `cov_test` rows, 27,975 `class_refs`; built-from `9d7ce0099f3`.
- **Consumer check:** `affected.sh` on a `HEAD~5..HEAD` diff with the v1
  artifact exits 0, sets no `force_full` and produces a valid UT selection;
  `impacted --file ItemServiceImpl.java` exits 0 with 4,512 tests.
- **Size note:** v1 is 51,650,560 bytes vs 18,579,456 legacy (2.78×), with
  fewer `cov_test` rows and 27,975 vs 14,857 `class_refs` (1.88×). The cause is
  not established here; the effect on upload/download time and artifact quota
  is UNVERIFIED.
- **PR-gate pickup:** verified for the selective UT path on PR #26 (throwaway,
  base `task/test-class-graph-phase0` at `9d7ce0099f3`, head `344eb81eb9f`),
  run `49119540425`: Test Affected (PR) SUCCESS in 4m31s over 31 reactor
  modules. Baseline `49113938816` accepted with provenance "built from
  9d7ce...", no fallback arm (no blast, `force_full` or touched-module),
  UT-only selection of
  `CollectionAdministratorsRequestItemStrategyTest`, IT empty. The test ran
  (1 test, 0 failures, 2.9s) and produced
  `TEST-org.dspace.app.requestitem.CollectionAdministratorsRequestItemStrategyTest.xml`;
  S3/S4 passed and the FQCN was exact.
- **PR-gate pickup, selective IT path:** verified on PR #29, run
  `49122750106`: Test Affected (PR) SUCCESS in 4m53s, 1 IT selected, 2 tests
  green, no fallback. Full-suite fallback and merge-patch remain
  **UNVERIFIED**.
- **Why it matters:** the legacy artifact is conservative (never a false
  green), but selective execution is disabled and the PR gate pays the full
  cost.
- **Owner milestone:** M6 (rollout) / M1 (index format).
- **Status:** OPEN (UT and IT paths verified; merge-patch and full-suite
  fallback UNVERIFIED). A Test Affected run on PR #25
  (`49114358378`) completed with failure after 40:59 min on the *legacy*
  baseline: full-reactor fallback and 2 test failures
  (`SubmissionFormsControllerIT.preferLanguageTest`,
  `VersionRestRepositoryIT.deleteVersionTest`). Runs `49113994373` and
  `49114532560` were cancelled.

### MF-12 — P2: `tools/test-graph/README.md` still says there is no Maven module

- **Evidence:** `tools/test-graph/README.md:14-16` describes "a single-file Java
  program (`TestGraph.java`) plus small shell drivers. No Maven module, no
  plugin", while `tools/test-graph/pom.xml` and
  `src/main/java/org/dspace/testgraph/scheduler/` exist since `d782581f650`.
- **Owner milestone:** M1/M2.
- **Status:** **FIXED** (docs-only, 2026-12-13): the README paragraph now
  names the scheduler Maven module.

### MF-13 — P1: `gate-integrity` never starts on `pull_request_target`

- **Evidence (2026-12-13):** on throwaway PRs #24/#25 every
  `pull_request_target` workflow startup-fails with **0 jobs** in this
  repository (`Gate integrity`, `Check for merge conflicts`), while
  `pull_request` workflows run (Tooling checks: #24 SUCCESS in 2m9s, #25
  SUCCESS in 3m21s). A minimal push-triggered probe workflow succeeded.
  Running the real gate step locally against PR #24 exits 1 and prints
  `::error::This PR modifies the test pipeline / gate itself` plus 71
  protected paths; those match the PR files API exactly (filename +
  previous_filename).
- **Resolution (external, 2026-12-13):** after the startup failures had
  persisted for hours, `pull_request_target` workflows resumed following a
  user intervention. The cause was not determined and no code change was
  made; a recurrence cannot be excluded.
- **Why it matters:** the gate logic is validated, but while the workflow
  startup-failed the required `gate-integrity` check was never reported, so the
  ruleset could not be satisfied by a normal run. It fails closed (blocked PRs)
  rather than open, unless a bypass applies (repository admins can bypass with
  `bypass_mode: always`; see MF-14).
- **Owner milestone:** M6 (repository settings).
- **Status:** **FIXED** (external, 2026-12-13, cause undetermined). No code
  defect was demonstrated: startup resumed after a user intervention. The root
  cause is unknown, so keep monitoring for a recurrence.

### MF-14 — P2: S1 enforcement is partial: no code-owner review requirement

- **Evidence (superseded):** ruleset `23280515` "Require pipeline gate check"
  required the status checks `gate-integrity` and `affected-tests` only. It had
  no `pull_request` rule, so review from code owners was not required even
  though `.github/CODEOWNERS` exists.
- **Resolution (external setting, 2026-12-13):** ruleset `23280515` now has a
  `pull_request` rule: 1 approval, code-owner review, stale review dismissal on
  push, thread resolution. Bypass: repository admin role, `bypass_mode:
  always`. PR #35 showed `BLOCKED` / `REVIEW_REQUIRED`, consistent with the rule
  being enforced. With a single owner, merging still needs the admin bypass or
  a second person's approval.
- **Severity rationale (P2, not P1):** `gate-integrity` is a required check
  and, when it runs, rejects PRs touching protected paths (verified against PR
  #24); no bypass of that check is demonstrated. The missing code-owner review
  is a defense-in-depth gap, not a demonstrated gate bypass.
- **Why it matters:** before the ruleset change, a PR touching `tools/`,
  `.github/` or `pom.xml` needed only the two checks, not a CODEOWNER
  approval; S1's protection was weaker than the in-tree design intends.
- **Owner milestone:** M6 (repository settings).
- **Status:** **FIXED** (external setting, 2026-12-13). Residual: the
  repository-admin bypass still allows a self-merge for the sole owner.

### MF-15 — P1: The execution plan had no consumer

- **Evidence (original, 2026-12-13):** `test-affected.yml:206-340` generated
  `execution-plan.json` behind `TEST_GRAPH_PLAN` and uploaded it as the
  `execution-plan` artifact; the run arms still executed from `ut.csv`/`it.csv`,
  and `MavenRunnerAdapter`, `MavenTestRunner`, `WaveExecutor` and
  `SpeculativeScheduler` were referenced only inside `src/.../scheduler/` and
  its tests.
- **Resolution in tree (2026-12-14, commits `9ca8ab778e8`, `c2bfde9893d`,
  `c8bbfabe8f0`):** `ExecuteCommand` (`ExecuteCommand.java`) reads and validates
  the serialized plan, executes every wave through `WaveExecutor` +
  `MavenTestRunner`, writes deterministic `execution-results.json` and
  `execution-metrics.json` through temporary siblings and atomic renames,
  requires an explicit `--universe` (never inferred from the selection), and
  refuses a plan over 64 MB (`MAX_PLAN_BYTES`). `test-affected.yml:519-548`
  invokes it behind `TEST_GRAPH_PLAN` (default `'false'`, `:45`) and
  `:553-567` uploads results + metrics as the `execution-results` artifact.
  Its exit code is part of the gate when the flag is on, and `ExecuteCommandTest`
  covers all-wave execution, exit codes, the universe checks, the size cap and
  the atomic-output failure path (26 tests).
- **Residual:** the flag is off by default and no live PR has run the plan
  path; the legacy arms still own the selection and also run.
- **Owner milestone:** M6 L408 (consumer), M2 (runner).
- **Status:** **FIXED-IN-TREE** (2026-12-14). Live verification pending.

### MF-16 — P1: The PR gate diffs from the PR base, not from the index `built-from`

- **Evidence:** `test-affected.yml:185,231,355` sets
  `BASE_SHA="${{ github.event.pull_request.base.sha }}"`, and `:276`/`:367`
  diff `$BASE_SHA...$HEAD_SHA`. `built-from.txt` is only validated for
  existence, 40-hex shape and ancestry (`:104-124`). SPEC §13.1 requires the
  baseline diff to start from the index's `built-from` commit, with a fallback
  when the shallow fetch cannot resolve it; PLAN M6 L410 is unticked.
- **Resolution (2026-12-14, commit `21632a5dba0`):** the diff base is the
  index `built-from` when it is 40-hex and an ancestor of both HEAD and the PR
  base, **unioned** with the PR base diff (`--union-base`, `diff_union_files`)
  so a revert between `built-from` and the base cannot narrow the selection.
  A diverged lineage is logged loudly and falls back to the PR base; an
  unresolvable `built-from` still fails closed to the full suite. Harness
  M6-PROV pins the revert scenario (test changed between `built-from` and base:
  missed by the PR-base diff alone, caught by the union).
- **Why it matters:** when the index was built from an older commit than the PR
  base, the changes between `built-from` and the base are not analyzed, which
  can under-select tests. Conversely a stale index is silently trusted.
- **Owner milestone:** M6.
- **Status:** **FIXED-IN-TREE** (2026-12-14). Residual: `merge-patch.yml` still
  diffs from `built-from` alone (index maintenance, outside the PR gate).

### MF-17 — P1: The §13.1 failure policy was not implemented in the gate

- **Evidence (original):** `WaveExecutor` (M2) keeps executing groups after a
  failure and `SpeculativeScheduler` never cancels running groups (covered by
  scheduler tests); but the executable gate was one Maven invocation per arm,
  with no result aggregation and no "all planned runs still execute; the gate
  fails if any run fails" policy. SPEC §13.1; PLAN M6 L411.
- **Resolution in tree (2026-12-14):** the flag-gated plan consumer implements
  the policy in the gate: `ExecuteCommand` dispatches every wave even after a
  failure and exits 1 if any identity is not DONE (`ExecuteCommand.java:30-35,
  63-71`), covered by `ExecuteCommandTest.allGroupsExecuteBeforeExitingWhenOneFails`
  and `skippedIdentityIsNotGreen`; `test-affected.yml:519-548` runs it when
  `TEST_GRAPH_PLAN` is on. The legacy arms remain one Maven invocation each.
- **Residual:** the flag is off by default, so no live run has exercised the
  policy end to end.
- **Owner milestone:** M6.
- **Status:** **FIXED-IN-TREE** (plan path, 2026-12-14).

### MF-18 — P2: `gate-integrity` does not validate index or plan provenance

- **Evidence:** `gate-integrity.yml:28-60` only rejects PRs whose file list
  touches protected paths (`.github/`, `tools/`, `dspace-test-trace/`,
  `pom.xml`). Index provenance (`built-from` 40-hex + ancestry) is checked
  inline in `test-affected.yml:104-124`; no artifact provenance check exists in
  `gate-integrity`. SPEC §13.1-TRUST; PLAN M6 L409 and the `gate-integrity.yml`
  note in PLAN §9.
- **Resolution (2026-12-14, commit `21632a5dba0`):** no duplicated check was
  added. `gate-integrity.yml` documents that its provenance role is protecting
  the validating code (`.github/`, `tools/`), while artifact provenance stays
  inline and run-scoped in `test-affected.yml` (40-hex, ancestry of HEAD and
  base, union diff). Defense in depth is not added.
- **Why it matters:** defense in depth: if the inline check regresses, the gate
  that is meant to certify the pipeline does not notice.
- **Owner milestone:** M6.
- **Status:** **FIXED (documented, 2026-12-14)**: the split of responsibility is
  explicit; the residual is the absence of a second, independent check.

### MF-19 — P2: M3 history and risk scoring did not reach scheduling

- **Evidence (original):** `TestHistoryRepository`, `RiskScorer`,
  `PriorityCalculator` and `FlakyTestAnalyzer` were referenced only within
  `scheduler/` and its tests; `SpeculativeScheduler`/`WaveExecutor` never
  called them. `PriorityCalculator` implemented `P(failure) * impact /
  max(duration, minDuration)`, not the SPEC §5.3 `Risk / max(Duration,
  min_duration)`. PLAN M3 L252 and DoD L283 were unticked.
- **Resolution in tree (2026-12-14, commits `d9aa384efe9`, `25c655f3cd4`):**
  - `PriorityCalculator` implements `Risk / max(Duration, min_duration_ms)` with
    a 1000 ms floor and a `[0,1]` risk clamp (`PriorityCalculator.java:20-79`);
    `PriorityCalculatorTest` (8 tests).
  - `RiskEnrichmentStage` enriches every candidate (risk, duration, priority,
    flaky reasons) and `PRIORITY_ORDER` sorts stable tests first, then higher
    priority, then identity; flaky tests are deprioritized, never excluded
    (`RiskEnrichmentStage.java:66-69`). `SpeculativeScheduler` ranks each wave
    with it (`SpeculativeScheduler.java:444-453`); `RiskEnrichmentStageTest`
    (9 tests).
  - `RetentionPolicy` prunes the history store and `ExecuteCommand` applies it
    when `--history`/`--retention` are passed (`ExecuteCommand.java:250-275`);
    `RetentionPolicyTest` (7 tests).
- **Residual:** durations persisted in history are per Maven group (the report
  parser exposes no per-testcase time); the service-criticality data source is
  undecided. `test-affected.yml` now downloads, passes and re-uploads the
  history artifact, and `ExecuteCommand` records this run's verdicts before
  retention pruning, so the store learns across runs.
- **Owner milestone:** M3.
- **Status:** **FIXED-IN-TREE** (2026-12-14). Enabled in the plan path; the
  plan path itself is still flag-gated and not live-verified.

### MF-20 — P2: Shadow Validation races the selective artifacts on `synchronize`

- **Evidence (2026-12-14, live on PR #36):** the `pull_request`
  `synchronize` event starts `shadow-validation.yml` together with
  `test-affected.yml`; the replay job then finds no `execution-results`
  artifact (produced minutes later by Test Affected) and ends "not measured"
  (fail-open, exit 1 in a continue-on-error job). Re-adding the `shadow` label
  after Test Affected completed made the replay run correctly (run
  `49239263881`, report artifact published).
- **Why it matters:** sampled runs triggered by pushes systematically measure
  nothing unless re-triggered, while still consuming the monthly budget count.
- **Owner milestone:** M5.
- **Resolution in tree (2026-12-14, branch `ws/mf20`, commits `eed5c210d4d`,
  `b5354569c90`):** the replay is triggered by `workflow_run` on Test Affected
  completion; PR number, head SHA and run id come from the payload (fork PRs
  resolved from the head SHA); the budget counts published shadow reports
  instead of workflow starts; an unresolved PR is skipped instead of sampled
  as PR 0; the manual `shadow` label path only reuses completed runs. Probe:
  `tests/run-shadow-workflow-checks.sh` (57 assertions, red on the old
  workflow). Residual: the budget undercounts when the repository retention
  cap is below 90 days, and the report artifact is charged even when the
  report step exits 1.
- **Status:** **FIXED-IN-TREE** (2026-12-14), reviewed APPROVE. `workflow_run`
  only activates from the default branch's workflow file.

---

## Closed findings (deduplicated from ROUND3/ROUND4)

Original labels kept for traceability. Severity mapped: BLOCKER→P0, HIGH→P1,
MED/LOW/NIT→P2.

### M1–M3 findings closed in this update

| ID | Sev | Finding | Evidence that it is fixed | Status |
| --- | --- | --- | --- | --- |
| MF-01 | P1 | Spring annotation attributes were not modeled | `AnnotationCollector` visits attributes (`TestGraph.java:411`+); Spring test annotations handled at `TestGraph.java:382-390`; `tests/run-spring-annotation-checks.sh` → **8 passed, 0 failed** (2026-12-13) | **FIXED** |
| MF-07 | P2 | Per-class report assertion matched simple names, not `(module, FQCN)` | `affected.sh:305-310` writes `ut-fqcn.csv`/`it-fqcn.csv`; the S4 block asserts the exact FQCN when the sidecar is present and keeps the simple-name floor otherwise (`test-affected.yml:305-343`, mirrored in `merge-patch.yml`); the harness covers exact match, same-simple-name decoy, absent and empty sidecar, and a mutation that removes `fqcn_check` | **FIXED** (floor remains only without a sidecar) |
| MF-08 | P2 | Backstop duplicated; merge-patch copy untested | `merge-patch.yml:303` now purges stale reports before the run, matching `test-affected.yml:226` | **FIXED** (residual: the harness still extracts only the test-affected S4 copy, so mirror drift can recur unnoticed) |

### ROUND3/ROUND4 findings

| ID | Sev | Finding | Evidence that it is fixed at this HEAD | Status |
| --- | --- | --- | --- | --- |
| S1 | P0 | PR can rewrite its own gate workflow | `gate-integrity.yml` runs on `pull_request_target` from the base branch; `.github/CODEOWNERS` protects `.github/`, `tools/`, `dspace-test-trace/`, `pom.xml`; harness S1 passes; the real gate step rejects PR #24 (71 paths match the files API) | **FIXED** (in-tree gate + external enforcement): ruleset `23280515` requires `gate-integrity` + `affected-tests` plus 1 approval and code-owner review (MF-14); `pull_request_target` startup resumed 2026-12-13 with cause undetermined (MF-13). Residual: repository-admin bypass |
| S2 | P0 | `--diff-filter=ADMR` hides typechanges | `--no-renames --diff-filter=ADMRT` in `affected.sh:58,155`, `test-affected.yml:191`, `merge-patch.yml:205`; harness S2/S8 | **FIXED** |
| S3 | P1 | Committed fake report satisfies the zero-report backstop | stale reports deleted before the run (`test-affected.yml:226`, mirror `merge-patch.yml:303`); zero-report backstop after it (`:269`) | **FIXED** (mirror gap closed: MF-08) |
| S4 | P1 | Backstop is global, not per selected class | per-named-class assertion added (`test-affected.yml:305-343`, `merge-patch.yml` mirror); exact-FQCN sidecar check with simple-name floor; harness S4 | **FIXED** (residual MF-07 closed) |
| S5 | P1 | Blast regex misses `src/`, `dspace-test-trace/`, Dockerfile, checkstyle | `BLAST_RE` extended (`pipeline-lib.sh:29`); harness S5 | **FIXED** |
| S6 | P1 | JaCoCo agent 0.8.15 vs core/plugin 0.8.14 | all JaCoCo versions are 0.8.14 (`pom.xml:438,746,1528`) | **FIXED** |
| S7 | P2 | Per-invocation `.exec` overwrite can drop parameterized coverage | stable `__N` suffix (`PerTestCoverage.java:147-164`); harness S7 | **FIXED** |
| S8 | P2 | Rename detection hides the deleted guarded path | `--no-renames` everywhere (same as S2); harness S2/S8 | **FIXED** |
| S9 | P2 | Silent tool failure looks like an empty affected set | `impacted_for` records nonzero exits in `ERR_LOG`; guard fails loud (`affected.sh:93-103,212-217`); harness S9 | **FIXED** |
| S10 | P2 | merge-patch advances the baseline with zero tests on unclassified changes | module/full-reactor fallback added (`merge-patch.yml:225-247`); harness S10 | **FIXED** |
| S11 | P2 | Harness never run in CI | `tooling-checks.yml` runs `run-local-checks.sh` on PR/push | **FIXED** |
| S12 | P2 | Unsharded annotation-bearing test classes are silently dropped | `split-tests.sh` fails loud on unmatched test classes; harness S12 | **FIXED** |
| S13 | P2 (LOW) | `--base` wins over `--configfile` in `refine` | config-file override (G5) at `TestGraph.java:1714-1720` | **FIXED** |
| S14 | P2 (NIT) | Actions pinned to moving tags | commit SHAs; harness S14 | **FIXED** |

### Documentation corrections made in this reconciliation

| ID | Sev | Finding | Fix | Status |
| --- | --- | --- | --- | --- |
| D1 | P1 | `BASELINE.md` §4 claimed a failing affected test still merges coverage | Corrected: the run step exits 1, later steps/upload are skipped, prior baseline stays; noted the stale workflow comment and the SPEC §10 contradiction | **FIXED** in `BASELINE.md` |
| D2 | P2 | `BASELINE.md` §7 claimed the local harness cannot run here | Corrected: at HEAD 19 PASS, exit 0, 2026-12-13; the `ctx_execute` context.db failure is a sandbox issue unrelated to the shell harness; §9 checkbox closed. At `9e7c6613c15` the worktree harness passes too (see `STATUS.md`). | **FIXED** in `BASELINE.md` |
| D3 | P2 | `BASELINE.md` §4 matrix omitted `gate-integrity.yml` and understated the merge-patch trigger | Added the row and corrected the trigger | **FIXED** in `BASELINE.md` |

---

## Normative-content note

AC11, the phase tagging / release-gating text and the related additions in
`SPEC.md` and `PLAN.md` are user-authored normative content (confirmed by the
user). They are not findings and are not tracked here. `SPEC.md` was not
modified by this reconciliation; `PLAN.md` changed only in checkbox lines.

---

## Remaining unverified items

| Item | Why unverified | What is needed |
| --- | --- | --- |
| S1 enforcement bypass | Ruleset `23280515` now requires `gate-integrity` + `affected-tests`, 1 approval and code-owner review, but repository admins bypass with `bypass_mode: always` (read 2026-12-13) | Decide whether the admin bypass is acceptable with a single owner, or require a second reviewer |
| `gate-integrity` startup root cause | `pull_request_target` workflows startup-failed with 0 jobs for hours, then resumed after a user intervention on 2026-12-13; the cause is unknown | Root-cause it if the startup failure recurs (MF-13) |
| Landing the branch | Push of the earlier snapshot is verified (tip `9d7ce0099f3`); the M2-M6 merges at `a25a9415455` were not re-checked against the remote, and merging the real branch PR under the ruleset is not verified | Push the merged branch, open the real PR and merge (self-approval rules included) |
| CI timings, first feedback, fallback frequency | Measured: baseline rebuild ~16 min, Tooling checks 2m9s/3m21s, selective Test Affected 4m31s (PR #26), selective IT 4m53s (PR #29), full-reactor fallback 40:59 min (PR #25, run `49114358378`). Merge-patch timing and fallback frequency are still missing (gap analysis 2026-12-13) | Run merge-patch and collect fallback frequency across PR runs in `BASELINE.md` §7 |
| Artifact-size impact | The format-v1 artifact is 2.78× the legacy size (51.7 vs 18.6 MB); transfer time and quota impact were not measured | Measure upload/download time and confirm the retention policy |
| Recall / selection-ratio baseline | The harness and the shadow workflow execute live (run `49239263881` on PR #36: 1 replay entry; 2 full-suite failures classified flaky on rerun and excluded; 0 unexplained; bound **not met** - 0 counted failure events and the corpus floor unmet), but no registered corpus has been run, so the 99% Clopper-Pearson bound (§13-QG5) is unmeasured | Run the registered corpus (`CorpusManifest`, >= 300 PRs / 368 failure events), publish the reports and compare against the M0 baseline |
| Plan-driven execution | Live-validated on 2026-12-14 (PR #36, run `49238557339`): 1 planned candidate, `ExecuteCommand` ran it (DONE, exit 0, 5835 ms) and published `execution-results`/`execution-metrics`; rollback validated (run `49239443796`: plan steps skipped with the flag off, legacy path green). The flag stays default-off and the plan is not the sole gate | Keep it off until shadow recall is proven; then enable it as the sole gate |
| PR gate diff base | Landed at `21632a5dba0`: the diff base is the index `built-from` when verifiable and ancestor of the PR base, unioned with the PR base diff; shallow-fetch fallback is stubbed in the harness, not exercised against a real shallow clone; `merge-patch.yml` still diffs from `built-from` alone | Exercise the fallback on a real shallow checkout and decide whether merge-patch needs the union |
| §13.1 failure policy in CI | Implemented in the flag-gated plan consumer (`ExecuteCommand`), never exercised live (MF-17) | Run the plan path on a PR where one planned group fails and confirm all groups execute |
| Index provenance in `gate-integrity` | Split of responsibility documented (MF-18): `gate-integrity` protects the validating code, artifact provenance stays inline in `test-affected.yml`; no independent second check | Decide whether defense in depth warrants a check in `gate-integrity` |
| M3 scheduling integration | History/risk/priority are used by `SpeculativeScheduler` and available via `ExecuteCommand --history`, but the workflow does not pass `--history` (MF-19) | Wire a persisted history file into the CI plan path |
| Metrics publication | `execution-metrics.json` is uploaded only behind the flag; durations are the Maven process duration per group, not per test (MF-02 residual) | Run the plan path live and parse per-test durations from the reports |
| Live M6 plan artifact | The `TEST_GRAPH_PLAN` flag is default-off and has not been enabled on a real PR; the plan step is covered only by the AC01/AC02 harness probes and `PlanCommandTest` | Enable the flag on a throwaway PR and audit the uploaded `execution-plan` artifact |
| M4/M5 integration | M4 dispatch/locks/reports are integrated in `WaveExecutor`, but no production caller injects a `ResourceResolver`/`ResourceLockManager`; shared IT resources are not identified and the IT-collision DoD has no validation suite. M5 has the shadow workflow but no measured corpus | Identify shared IT resources, add an IT collision suite, and execute the shadow corpus |
| Test-class counts (210 UT / 305 IT) | Not re-measured during this pass | Re-run `split-tests.sh` per module |
| Harness concurrency safety | Running the three harnesses at the same time produced one `R2 affected.sh run crashed`; run alone, `run-local-checks.sh` passes | Reproduce and fix, or document that the harnesses must run sequentially |
