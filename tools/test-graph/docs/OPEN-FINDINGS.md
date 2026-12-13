# Open Findings Register

- **Repository:** DSpace/DSpace as configured by the `DSpace` remote (the
  checkout also has `origin` = 4Science/DSpace and `vins-fork` =
  vins01-4science/DSpace). The branch tracks
  `vins-fork/task/test-class-graph-phase0` at `3faa5f1e7b5`; the four commits
  above it are local and not pushed.
- **Branch:** `task/test-class-graph-phase0`.
- **Re-verified at:** HEAD `9e7c6613c15` (2026-12-13), plus the published
  `impact-index` artifact from run `37292277650` where explicitly marked.
- **Sources deduplicated:** `ROUND3-ADVERSARIAL-REVIEW.md` (S1–S14),
  `ROUND4-FIX-PLAN.md` (S2/S5/S8/S3/S4, S1 deferred), an adversarial reading of
  `SPEC.md`, `PLAN.md`, `BASELINE.md` and the current workflows, and the
  M1–M3 implementation (`tools/test-graph/pom.xml` + `src/`).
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

- **Evidence:** `PLAN.md` M5 required metrics list lacks average test duration
  and regression escape rate; selection percentage appears only in a task line,
  not in the required list. SPEC §11 requires all three. No M5 code exists
  (M1–M3 scheduler/history code does not publish metrics).
- **Owner milestone:** M5.
- **Status:** OPEN. See `TRACEABILITY.md` §2.

### MF-03 — P2: Database migrations have no impact mapping

- **Evidence:** `.sql` is unclassified by `affected.sh` (only Java, cfg/
  properties/yml/yaml, Spring XML and other XML are routed). The gate falls back
  to touched-module suites or the full reactor (`test-affected.yml` fallback
  arms `:232-290`; `merge-patch.yml:350-356`). 148 `.sql` files
  under `dspace-api`. No PLAN task covers them.
- **Owner milestone:** M1 (currently unassigned in PLAN).
- **Status:** OPEN. Fallback is safe but imprecise.

### MF-04 — P2: merge-patch header comment contradicts the code and SPEC §10

- **Evidence:** `merge-patch.yml:18-20` says affected-test failures are
  "coverage loss, not merge blockers", but every affected-test run exits 1 on
  failure (`merge-patch.yml:330,341,346,356`), so the built-from update
  (`:509`) and artifact upload (`:511-518`) are skipped. SPEC §10 requires index
  maintenance to stay separate from functional test success.
- **Owner milestone:** M6 (workflow ownership).
- **Status:** OPEN. The code is correct; the comment must be corrected or
  removed. (Not edited here: documentation ownership covers `docs/` only.)

### MF-05 — P2: M0 gate is still open while M1–M3 are delivered

- **Evidence:** M1–M3 code is committed at `d782581f650`
  (`tools/test-graph/pom.xml` + `src/main/java/org/dspace/testgraph/scheduler/`),
  but `BASELINE.md` §9 still has open M0 items (CI timings, analysis-vs-bootstrap,
  recall baseline, packaging decision, savings target) and `PLAN.md` M0 says M1
  must not start until they are closed. No packaging decision record exists in
  `docs/`. The M0 inspection checkboxes were updated in this pass; the gate
  items remain `[ ]`.
- **Owner milestone:** M0/M1.
- **Status:** OPEN. Either the M0 items need closing/updating or the M1–M3 work
  needs a documented exception.

### MF-06 — P2: AC01 has no explicit compatibility test

- **Evidence:** SPEC §12 AC01 requires existing workflows to keep working
  without the scheduler. There is no regression that runs the legacy path with
  the feature flag off; only the continued existence of the workflows is
  evidence. PLAN M6 covers the flag but lists no AC01 test.
- **Owner milestone:** M6.
- **Status:** OPEN.

### MF-09 — P1: M2 group verdict can report a false green

- **Evidence:** `WaveExecutor` runs one Maven command per `(module, test type)`
  group and projects the command verdict onto every identity of the group.
  `MavenRunnerAdapter` passes `-Dsurefire.failIfNoSpecifiedTests=false` and
  `-Dfailsafe.failIfNoSpecifiedTests=false`, so a renamed or never-run selected
  class still exits 0. With a real runner that maps exit 0 to `DONE`, every
  member of the group would be reported `DONE` even though the class never
  executed (the ROUND3 S4 class of false green).
- **Why it matters:** a false green hides a test that no longer exists or that
  the filter did not match, which is exactly the case selective execution must
  not mask.
- **Owner milestone:** M2 (execution). Follow-up task: parse the Surefire and
  Failsafe XML reports per class and mark a selected-but-absent class
  `FAILED`/`SKIPPED` explicitly; keep the process exit code only as a coarse
  fallback. The limitation is also documented in `WaveExecutor`'s Javadoc.
- **Mitigation now in the CI gate (not in the scheduler):** `affected.sh` writes
  `ut-fqcn.csv`/`it-fqcn.csv` next to `ut.csv`/`it.csv` (`affected.sh:305-310`)
  and `test-affected.yml` (mirrored in `merge-patch.yml`) asserts a
  `TEST-<fqcn>.xml` report for every selected FQCN when the sidecar is present,
  with the simple-name check kept as a floor. That backstop is closed as MF-07;
  it does not change the scheduler's group verdict.
- **Status:** OPEN, documented M2 limitation. No real runner exists yet (tests
  inject a fake), so no current behavior depends on the exit code.

### MF-10 — P2: M2 concurrency/robustness residuals

- **Evidence (M2 code at `d782581f650`):**

  | Item | Evidence | Status |
  | --- | --- | --- |
  | Re-entrant drain | `drain()` detects the draining thread and returns an empty list (`SpeculativeScheduler.java:99-114`); no dedicated test. | OPEN (untested) |
  | Null dispatcher result | Converted to a FAILED result for every group member (`SpeculativeScheduler.java:180-183`); tested (`SpeculativeSchedulerTest.java:257`). | FIXED (covered) |
  | Timing-based concurrency test | The serialization test waits 300 ms and asserts the second drain did not start (`SpeculativeSchedulerTest.java:337`); flaky under load and only proves a 300 ms window. | OPEN |
  | `Throwable` converts VM errors | `catch (Throwable)` in `WaveExecutor.java:128` and `SpeculativeScheduler.java:184` turns `OutOfMemoryError`/`StackOverflowError` into FAILED results; a test pins the behavior (`WaveExecutorTest.java:185`). | OPEN (design) |
  | Uninterruptible lock | `drainLock.lock()` (`SpeculativeScheduler.java:100`) cannot be interrupted while waiting. | OPEN |

- **Why it matters:** a VM error is masked as an ordinary test failure, and a
  drain waiting on the lock cannot react to cancellation.
- **Owner milestone:** M2.
- **Status:** OPEN.

### MF-11 — P2: the published impact-index baseline is legacy, so the consumer forces the full reactor

- **Evidence (measured from the published artifact, 2026-12-13):** artifact
  `impact-index` from run `37292277650` (`Impact Index (baseline)`,
  vins01-4science/DSpace, head `3faa5f1e7b5`, success). `root-index.sqlite` is
  18,579,456 bytes; `PRAGMA user_version=0`; `meta` holds only
  `reflection_model=1` (no `format_version`, `source_commit` or
  `content_hash`); it contains 5,857 `cov_test` rows and 14,857 `class_refs`
  rows. `built-from.txt` is `3faa5f1e7b587db6bf3074b52de4d172f049a0ae`. The new
  consumer rejects it with exit 3 (`TestGraph.java:2085-2095`) and `affected.sh`
  turns exit 3 into `force_full`, so every PR runs the full UT+IT reactor until
  `impact-index.yml` republishes a `format_version=1` baseline.
- **Why it matters:** conservative (never a false green), but selective
  execution is effectively disabled and the PR gate pays the full cost.
- **Owner milestone:** M6 (rollout) / M1 (index format).
- **Status:** OPEN. Needs one full baseline rebuild with the new format.

### MF-12 — P2: `tools/test-graph/README.md` still says there is no Maven module

- **Evidence:** `tools/test-graph/README.md:14-16` describes "a single-file Java
  program (`TestGraph.java`) plus small shell drivers. No Maven module, no
  plugin", while `tools/test-graph/pom.xml` and
  `src/main/java/org/dspace/testgraph/scheduler/` exist since `d782581f650`.
- **Owner milestone:** M1/M2.
- **Status:** OPEN. The README is outside this documentation pass's `docs/`
  ownership.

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
| S1 | P0 | PR can rewrite its own gate workflow | `gate-integrity.yml` now runs on `pull_request_target` from the base branch; `.github/CODEOWNERS` protects `.github/`, `tools/`, `dspace-test-trace/`, `pom.xml`; harness S1 passes | **FIXED-IN-TREE** — branch-protection requirements are **UNVERIFIED** (need GitHub settings: required `gate-integrity` check + code-owner review) |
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
| S1 enforcement | Branch protection and code-owner review are GitHub settings, not files | Confirm required `gate-integrity` check and "Require review from Code Owners" on the target branch |
| Landing the four local commits | `gate-integrity.yml` rejects PRs touching `tools/`, `.github/` or `pom.xml`; `.github/CODEOWNERS` has a single owner (`@vins01-4science`); the branch is 4 ahead of `vins-fork/task/test-class-graph-phase0` and not pushed | Validate push, PR and approval on GitHub (self-approval rules included) |
| CI timings, first feedback, fallback frequency | Need Actions run history | Read the target repository's Actions history and record it in `BASELINE.md` §7 |
| Recall / selection-ratio baseline | Needs the replay harness (M5) and full-suite results | Build the M5 replay harness |
| Maven suite re-execution during this pass | Not run here: the `ctx_execute` sandbox fails with `context.db schema is version 10, expected 6`; the last Surefire reports (2026-12-13T13:22) are 162/162 green and no source is newer | Run `mvn -f tools/test-graph/pom.xml test` on a working shell |
| Test-class counts (210 UT / 305 IT) | Not re-measured during this pass | Re-run `split-tests.sh` per module |
| Harness concurrency safety | Running the three harnesses at the same time produced one `R2 affected.sh run crashed`; run alone, `run-local-checks.sh` passes | Reproduce and fix, or document that the harnesses must run sequentially |
