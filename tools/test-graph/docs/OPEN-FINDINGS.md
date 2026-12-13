# Open Findings Register

- **Repository:** DSpace/DSpace as configured by the `DSpace` remote (the
  checkout also has `origin` = 4Science/DSpace and `vins-fork` =
  vins01-4science/DSpace); the `vins01-4science/DSpace` identity named as the
  target in `PLAN.md` is **UNVERIFIED** as this checkout's identity. Branch
  `task/test-class-graph-phase0`.
- **Re-verified at:** HEAD `3faa5f1e7b5` (2026-12-13), plus the uncommitted
  working tree where explicitly marked.
- **Sources deduplicated:** `ROUND3-ADVERSARIAL-REVIEW.md` (S1–S14),
  `ROUND4-FIX-PLAN.md` (S2/S5/S8/S3/S4, S1 deferred), and an adversarial
  reading of `SPEC.md`, `PLAN.md`, `BASELINE.md` and the current workflows.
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

### MF-01 — P1: Spring annotation attributes are not modeled

- **Evidence:** `TestGraph.java:223-226` records an annotation's type descriptor
  as a class reference but returns no `AnnotationVisitor`, so `@Import(Foo.class)`,
  `@ContextConfiguration(classes = ...)`, `@ActiveProfiles(...)`,
  `@TestPropertySource(properties = ...)` and `@DynamicPropertySource` are
  invisible to the graph. No harness fixture covers them.
- **Why it matters:** SPEC §8 requires impact analysis for exactly these inputs.
  `BLAST_RE` (`pipeline-lib.sh:29`) mitigates `dspace/config/` changes only, not a
  Java-side annotation change.
- **Owner milestone:** M1 (impact model); possibly M2 Wave 2 for deep config.
- **Status:** OPEN. Closes when annotation attributes are indexed (or a
  conservative fallback fires on them) and a fixture proves it.

### MF-02 — P2: SPEC §11 metrics are not fully mapped into PLAN M5

- **Evidence:** `PLAN.md` M5 required metrics list lacks average test duration
  and regression escape rate; selection percentage appears only in a task line,
  not in the required list. SPEC §11 requires all three. No M5 code exists.
- **Owner milestone:** M5.
- **Status:** OPEN. See `TRACEABILITY.md` §2.

### MF-03 — P2: Database migrations have no impact mapping

- **Evidence:** `.sql` is unclassified by `affected.sh` (only Java, cfg/
  properties/yml/yaml, Spring XML and other XML are routed). The gate falls back
  to touched-module suites or the full reactor
  (`test-affected.yml:237-262`, `merge-patch.yml:225-247`). 148 `.sql` files
  under `dspace-api`. No PLAN task covers them.
- **Owner milestone:** M1 (currently unassigned in PLAN).
- **Status:** OPEN. Fallback is safe but imprecise.

### MF-04 — P2: merge-patch header comment contradicts the code and SPEC §10

- **Evidence:** `merge-patch.yml:18-20` says affected-test failures are
  "coverage loss, not merge blockers", but every affected-test run exits 1 on
  failure (`merge-patch.yml:288,299,304,314`), so the merge and artifact upload
  (`:369-430`) are skipped. SPEC §10 requires index maintenance to stay separate
  from functional test success.
- **Owner milestone:** M6 (workflow ownership).
- **Status:** OPEN. The code is correct; the comment must be corrected or
  removed. (Not edited here: documentation ownership covers `docs/` only.)

### MF-05 — P2: M1 code is uncommitted while the M0 gate is still open

- **Evidence:** `git status` at HEAD shows untracked `tools/test-graph/pom.xml`
  and `tools/test-graph/src/` (scheduler model, validator, serializer, Maven
  adapter and JUnit tests), while `BASELINE.md` §9 still has open M0 items
  (packaging decision, CI timings, recall baseline, savings target) and PLAN M0
  says M1 must not start until they are closed. No packaging decision record
  exists in `docs/`.
- **Owner milestone:** M0/M1.
- **Status:** OPEN. Either the M0 items need closing/updating or the M1 work
  needs a documented exception. Related: PLAN M0 checkboxes are stale (many
  completed tasks are still `[ ]`).

### MF-06 — P2: AC01 has no explicit compatibility test

- **Evidence:** SPEC §12 AC01 requires existing workflows to keep working
  without the scheduler. There is no regression that runs the legacy path with
  the feature flag off; only the continued existence of the workflows is
  evidence. PLAN M6 covers the flag but lists no AC01 test.
- **Owner milestone:** M6.
- **Status:** OPEN.

### MF-07 — P2: per-class report assertion matches simple names, not (module, FQCN)

- **Evidence:** the S4 fix (`test-affected.yml:281-288`, mirrored in
  `merge-patch.yml:322-337`) builds `base="${name##*.}"` and accepts any report
  whose FQCN ends with that simple name. `ut.csv`/`it.csv` are simple names
  (`affected.sh:225-232`). A stale/renamed selected class can therefore be
  satisfied by a different module's class with the same simple name.
- **Why it matters:** SPEC §4.6 says simple names must not be used as plan keys.
- **Owner milestone:** M1 (`(module, FQCN)` identity) / M6.
- **Status:** OPEN. Residual of ROUND3 S4.

### MF-08 — P2: the backstop is duplicated and only the test-affected copy is tested

- **Evidence:** `test-affected.yml:195-197` deletes stale reports before the run;
  the merge-patch mirror (`merge-patch.yml:318-341`) does not. The harness
  extracts the backstop only from `test-affected.yml`
  (`run-local-checks.sh:34`), so drift in the merge-patch copy goes unnoticed.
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
- **Status:** OPEN, documented M2 limitation. No real runner exists yet (tests
  inject a fake), so no current behavior depends on the exit code.

---

## Closed findings (deduplicated from ROUND3/ROUND4)

Original labels kept for traceability. Severity mapped: BLOCKER→P0, HIGH→P1,
MED/LOW/NIT→P2.

| ID | Sev | Finding | Evidence that it is fixed at this HEAD | Status |
| --- | --- | --- | --- | --- |
| S1 | P0 | PR can rewrite its own gate workflow | `gate-integrity.yml` now runs on `pull_request_target` from the base branch; `.github/CODEOWNERS` protects `.github/`, `tools/`, `dspace-test-trace/`, `pom.xml`; harness S1 passes | **FIXED-IN-TREE** — branch-protection requirements are **UNVERIFIED** (need GitHub settings: required `gate-integrity` check + code-owner review) |
| S2 | P0 | `--diff-filter=ADMR` hides typechanges | `--no-renames --diff-filter=ADMRT` in `affected.sh:58,155`, `test-affected.yml:191`, `merge-patch.yml:205`; harness S2/S8 | **FIXED** |
| S3 | P1 | Committed fake report satisfies the zero-report backstop | stale reports deleted before the run (`test-affected.yml:195-197`); zero-report backstop after it (`:269`) | **FIXED** (merge-patch mirror: MF-08) |
| S4 | P1 | Backstop is global, not per selected class | per-named-class assertion added (`test-affected.yml:276-295`, `merge-patch.yml:318-341`); harness S4 | **FIXED** (residual: MF-07) |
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
| D2 | P2 | `BASELINE.md` §7 claimed the local harness cannot run here | Corrected: at HEAD 19 PASS, exit 0, 2026-12-13 (current worktree: G6 fails on the uncommitted M1 format check); the `ctx_execute` context.db failure is a sandbox issue unrelated to the shell harness; §9 checkbox closed | **FIXED** in `BASELINE.md` |
| D3 | P2 | `BASELINE.md` §4 matrix omitted `gate-integrity.yml` and understated the merge-patch trigger | Added the row and corrected the trigger | **FIXED** in `BASELINE.md` |

---

## Normative-content note

AC11, the phase tagging / release-gating text and the related additions in
`SPEC.md` and `PLAN.md` are user-authored normative content (confirmed by the
user). They are not findings and are not tracked here. `SPEC.md` and `PLAN.md`
were not modified by this reconciliation.

---

## Remaining unverified items

| Item | Why unverified | What is needed |
| --- | --- | --- |
| S1 enforcement | Branch protection and code-owner review are GitHub settings, not files | Confirm required `gate-integrity` check and "Require review from Code Owners" on the target branch |
| CI timings, first feedback, fallback frequency, index size | Need Actions run history | Read the target repository's Actions history and record it in `BASELINE.md` §7 |
| Recall / selection-ratio baseline | Needs the replay harness (M5) and full-suite results | Build the M5 replay harness |
| Uncommitted M1 tests pass | Not executed during this documentation pass | `mvn -f tools/test-graph/pom.xml test` |
| Test-class counts (210 UT / 305 IT) | Not re-measured during this pass | Re-run `split-tests.sh` per module |
| Harness green in the current worktree | G6 now fails because the uncommitted M1 index-format check rejects its legacy fixture index | Update the G6 fixture (owned elsewhere) or rebaseline it against `format_version=1` |
