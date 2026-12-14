# Handoff - DSpace Test-Graph / Selective Test Execution

- **Date:** 2026-12-14
- **Repository:** `/home/vins/dev/projects/DSpace7/dspace-tcg-phase0`
- **Branch:** `task/test-class-graph-phase0` (fork default branch, protected)

## 1. State

- **Branch:** `task/test-class-graph-phase0`, upstream `vins-fork/task/test-class-graph-phase0` (`git@github.com:vins01-4science/DSpace.git`). The checkout also has `origin` = 4Science/DSpace and `DSpace` = upstream DSpace/DSpace; do not confuse them.
- **Tips:** the six workstreams of the 2026-12-14 parallel TDD batch are merged locally on top of `e525600a664`; nothing was pushed in this batch (the remote `vins-fork` tip was `3e99084eac7` at its start).
- **Working tree:** clean except the untracked root notes `A2-REFERENCES.md`, `ROUND3-ADVERSARIAL-REVIEW.md`, `ROUND4-FIX-PLAN.md` (user work; do not delete).
- **Last verification** (merged tree, 2026-12-14):
  - `mvn -f tools/test-graph/pom.xml test` -> **578 tests**, 0 failures, 0 errors, 0 skipped.
  - `bash tools/test-graph/tests/run-local-checks.sh` -> **ALL LOCAL CHECKS PASSED**, 359 PASS lines, 0 FAIL, 0 SKIP, exit 0 (it now also runs the module-identity, plan-CI and shadow-workflow probes).
  - `bash tools/test-graph/tests/run-merge-patch-checks.sh` -> not re-run in this batch; `merge-patch.yml` is unchanged and the last run passed.
- **Re-run them** (sequentially, never concurrently; use `flock /tmp/test-graph-harness.lock` if other agents may run them):
  ```bash
  mvn -f tools/test-graph/pom.xml test
  bash tools/test-graph/tests/run-local-checks.sh
  bash tools/test-graph/tests/run-merge-patch-checks.sh
  ```
- **Docs caveat:** STATUS.md, TRACEABILITY.md and OPEN-FINDINGS.md were reconciled with this batch; where a GitHub-evidence section still cites an older tip, the cited run remains the source.

## 2. Validated live vs not validated

| Item | Validated where | What remains |
| --- | --- | --- |
| Selective UT path | PR #26, run `49119540425`: format-v1 baseline, 1 UT, no fallback | - |
| Selective IT path | PR #29, run `49122750106`: 1 IT, 2 tests, no fallback | - |
| Plan generation | PR #36, run `49238557339`: 1 candidate, `fallbackReason=NONE` | - |
| Plan consumer (M6) | PR #36: `ExecuteCommand` ran the candidate (DONE, 5835 ms), published `execution-results` + `execution-metrics` | failure policy never exercised live; `--workers`/`--history` paths not live |
| Rollback | PR #36, run `49239443796`: flag false -> plan steps skipped, legacy path green | - |
| Shadow replay (M5) | PR #36, run `49239263881`: report published; 2 full-suite failures classified flaky, 0 unexplained | bound **NOT met**; no replay over the registered corpus |
| Shadow trigger (MF-20) | fixed in tree only | a live `workflow_run` shadow run |
| Provenance fail-closed | PR #36: baseline built from a dropped commit -> full suite (correct) | artifact source/branch validation (M6 L409) |
| Merge-patch / full-suite fallback pickup, v1 baseline | not validated | MF-11 |
| Resource-aware parallel execution (M4) | in-process suites only | a live parallel CI run with isolated `target/` dirs |
| Recall over the corpus (M5 DoD) | not validated | corpus replay + published bound |

## 3. Missing vs PLAN

**M0 - gate, OPEN (MF-05)**
- L68 baseline execution times: CI timings swept into `BASELINE.md` §7 (Test Affected UT/IT, plan generation, rollback, shadow replay, merge patch). Remaining: first-feedback breakdown and fallback frequency.
- L69 analysis time vs Maven/Spring/DB bootstrap per module/type: no report.
- L70 recall/selection-ratio baseline by replay: the corpus manifest is registered, the replay has not run.
- L71 packaging model decision: `tools/test-graph/pom.xml` exists and CI builds it, but `run.sh:34` still single-file launches `TestGraph.java`. **User decision** (Maven module vs single-file).
- L72 savings target and Phase 2 go/no-go: absent. **User decision.**
- DoD L92 ("M1 does not start until L68-L72 close"): violated, M1-M6 shipped. Close the items or record an explicit exception.

**M1**
- L104 implement the M0 packaging model: blocked on L71.
- L105 `(module, FQCN)` from `TestGraph`: **done in tree** (`test_modules` additive table, format stays 1; `--with-module`; `PlanCommand --selection-graph`; sidecar fallback). The workflow still groups with `find` until it is wired to the new path.

**M2 - Phase 2**
- L179 fast selection, L180 deep selection, L181 risk-enrichment selection, L182 asynchronous analysis orchestration. `RiskEnrichmentStage` ranks waves; selection itself is absent.

**M3**
- No unticked lines. Remaining, not a PLAN line: per-testcase durations (history stores per-group Maven durations) and the service-criticality source.

**M4**
- All task lines are now ticked in tree. DoD L329 is proven in-process by `IntegrationResourceCollisionTest`; a live parallel run with isolated `target/` dirs is still missing, and `-T` is deliberately not used (documented in `MavenTestRunner`).

**M5**
- No unticked lines, but DoD L382 is unmet: 0 unexplained false negatives and a 99% Clopper-Pearson lower bound over the corpus.
- **Corpus decision needed:** `corpus-manifest.json` has 410 entries but is labelled DEVIATION. Strict derivation (global-config exclusion) gives 284 < the pre-registered 300 floor, and 138/410 entries are not ancestors of this branch's HEAD (the branch is based on `main` at a July merge-base). Options: ratify a versioned protocol amendment, accept 284 below the floor, or re-register from current `main`. The strict report is at `/tmp/opencode/corpus-strict-report.md`.

**M6**
- L409 validate baseline provenance (source, branch, `built-from`): `built-from` shape/ancestry and fail-closed are implemented (MF-16), artifact source and branch are not validated.
- L415 preserve incremental index maintenance: merge-patch runs, v1-baseline pickup is unverified (MF-11).
- L417 step-level timeouts: **done** (plan/execute/history steps capped; job cap rebalanced).
- L418 cancellation/retry: **done** (concurrency group + JUnit interruption/retry test).

## 4. Missing vs SPEC

PARTIAL/MISSING only. Row-level table: TRACEABILITY §5.

**§2/§3**
- §2-F2 PARTIAL: no Maven module dependency model; module identity is now in TestGraph.
- §2-F5 PARTIAL: fast/deep selection and async orchestration absent (M2 L179-L182).
- §2-F6 PARTIAL: pool/locks in `WaveExecutor` and `ExecuteCommand --workers`; no live parallel run.
- §2-F7 PARTIAL: history ranks waves via `ExecuteCommand --history`, now persisted in CI; not live-verified.
- §2-F9 PARTIAL: shadow metrics exist, no measured recall or savings.
- §2-NF1 PARTIAL: AC01 probe only, no live flag-off run.
- §2-NF5 PARTIAL: reproducibility proven in-process only.
- §2-NF7 PARTIAL: metrics/results published behind the flag (PR #36); durations per Maven group, not per test.
- §3-P1 PARTIAL: plan path flag-gated, shadow recall unproven.
- §3-GATE MISSING: M0 measurements, shadow results, savings target (MF-05).
- §3-P2 PARTIAL: Phase 2 primitives integrated, none enabled in the pipeline.

**§4/§5**
- §4.1-MD MISSING: no Maven module dependency analysis.
- §4.2-TM COVERED in tree: module in the index and TestGraph output; workflow not wired.
- §4.2-HIST PARTIAL: retention caller-owned.
- §4.2-RES COVERED in tree: production resolver + locks; no live run.
- §4.4-EXEC PARTIAL: plan consumer ran live once (PR #36); failure policy not live.
- §4.4-MONO PARTIAL: Phase 2.
- §4.5-REP PARTIAL: reports published behind the flag; one shadow report; no corpus.
- §4.6-1 PARTIAL: the workflow still derives the module with `find`.
- §4.6-2 PARTIAL: the plan consumer runs Maven when the flag is on; legacy arms still own the selection.
- §5.2-RISK PARTIAL: service-criticality source undecided.
- §5.3-PRIO PARTIAL: formula implemented, CI path flag-gated.
- §5.4-FB PARTIAL: dependency-analysis failure aborts instead of full fallback.

**§7/§8**
- §7-HIST PARTIAL, §7-ENT PARTIAL: Phase 2 entities not integrated.
- §8-SBT PARTIAL: `properties=` not modeled.
- §8-DPS PARTIAL: deliberate global wildcard.
- §8-CFGCLASS PARTIAL: no Spring-specific end-to-end selection fixture.
- §8-MIG PARTIAL: `.sql` forces the full reactor (MF-03); no migration-to-test mapping.

**§9/§10**
- §9-WORKERS/UTIT/MAXCONC PARTIAL: pool integrated in `WaveExecutor`/`ExecuteCommand`, not configured in the gate.
- §9-RES COVERED in tree: locks integrated, shared IT resources modelled, collision suite in-process.
- §9-AGG PARTIAL: `ReportAggregator` unit-tested; no live parallel aggregation.
- §9-ISO PARTIAL: no `-T`, no live parallel reproducibility run.
- §10-PR3 PARTIAL: plan off by default.
- §10-PR4 PARTIAL: plan read and executed when `TEST_GRAPH_PLAN` is on (PR #36), never as sole gate.
- §10-PR5 PARTIAL: metrics artifact published live once.
- §10-PR6 PARTIAL: shadow workflow ran once (PR #36).
- §10-P2 PARTIAL: Phase 2 not enabled in CI.
- §10-IDX PARTIAL: merge-patch publication decoupled (MF-04); v1 pickup unverified.

**§11/§12/§13**
- §11-METRICS PARTIAL: 13 metrics computed, published once; group-level durations.
- §11-RECALL PARTIAL: no measured recall.
- §11-SHADOW PARTIAL: one shadow run, no corpus replay.
- §11-GT PARTIAL: classification implemented, one live replay only.
- §11-MDEF PARTIAL: selection ratio not gated.
- §11-STAT PARTIAL: CP bound computed/tested, never published from a corpus.
- §11-CORPUS PARTIAL: protocol, schema, harness and a registered manifest (DEVIATION); no replay.
- §11-COST PARTIAL: sample/cap/timeout configured, not exercised over a month.
- §11-GATE PARTIAL: nothing enforced.
- AC02 PARTIAL: index fixture + `ac02` probe, no PR end-to-end fixture.
- AC03 PARTIAL: cross-module assertions, no end-to-end fixture.
- AC04 PARTIAL: the UT plan group ran live (PR #36); Failsafe/IT plan path not live.
- AC05 PARTIAL: Phase 2, no async orchestration.
- AC06 PARTIAL: Phase 2; widening rule unit-tested only.
- AC07 PARTIAL: plan-level fallback absent; dependency-analysis failure aborts.
- AC08 COVERED in tree: collision suite + reproducibility, no live parallel run.
- AC09 PARTIAL: metrics published live; durations per Maven group, not per test.
- AC10 PARTIAL: one shadow replay; no full-suite comparison over a corpus.
- §13-QG1 PARTIAL: flag-off legacy path green in run `49239443796`; no broad regression run.
- §13-QG4 PARTIAL: shadow ran once, not over the corpus.
- §13-QG5 PARTIAL: bound unmeasured.
- §13-QG6 PARTIAL: recall baseline and savings target open.
- §13-QG7 PARTIAL: one shadow run, no corpus.
- §13.1-FAIL PARTIAL: implemented in the plan consumer, not exercised live.
- §13.1-TRUST PARTIAL: `gate-integrity` does not validate artifact provenance (MF-18, documented split).

(AC01 and AC11 are COVERED; §13.1-DIFF is DONE.)

## 5. Open findings

From `OPEN-FINDINGS.md` (the register can lag the live runs).
- **MF-05 OPEN:** M0 gate open while M1-M6 shipped.
- **MF-11 OPEN:** format-v1 pickup verified only for selective UT/IT; merge-patch and full-suite fallback unverified.
- **MF-15 OPEN:** the plan path is default-off and only one live run exists.
- **MF-16 OPEN:** `merge-patch.yml` still diffs from `built-from` alone.
- **MF-18 OPEN:** no independent artifact provenance check.
- **New residuals (not yet numbered):** the shadow budget undercounts when the repository retention cap is below 90 days; history durations are per Maven group; the corpus protocol deviation awaits a user decision.
- **Fixed in this batch:** MF-10, MF-19 (CI wiring), MF-20.

## 6. Next steps in order

**Now**
1. **[user decision]** Ratify the corpus deviation (protocol amendment / accept 284 / re-register from `main`), then run the shadow replay over it and publish the recall report.
2. **[agent]** Wire the module-identity path into `test-affected.yml` (`--with-module` + `PlanCommand --selection-graph`, keep the sidecars for moduleless rows, drop the `find` grouping) and update the AC02 probe; verify in a live plan run with `--workers` and `--history`.
3. **[user decision]** Close the M0 gate: packaging model (Maven module vs single-file), savings target and go/no-go (M0 L71/L72; MF-05).
4. **[agent]** MF-11: on a throwaway PR with a format-v1 baseline, run `merge-patch.yml` and a forced full-suite fallback; inspect the artifacts.
5. **[agent]** M6 L409: validate artifact source/branch against `built-from` and test it.

**After that**
6. **[agent]** Maven module dependency model (§4.1-MD) and `.ftl`/unclassified resources.
7. **[agent]** Dependency-analysis failure -> full-suite fallback (§5.4-FB).
8. **[agent]** Per-testcase durations in `TestReportParser` so history records real durations.

## 7. Traps and environment rules

- **Never `-pl` for DSpace reactor builds/tests**: the test environment is only generated by the root reactor. Run `mvnd` from the repo root. The scheduler module has its own pom: `mvn -f tools/test-graph/pom.xml test`.
- **DSpace ITs on JDK 21**: add `-Djava.security.manager=allow` to `-Dtest.argLine`; never name a `@Before` method `setUp()` in a subclass of `AbstractIntegrationTestWithDatabase`.
- **@author convention**: every new Java file gets `@author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)`.
- **Protected paths**: `tools/`, `.github/` and `pom.xml` trigger `gate-integrity` and code-owner review. The branch is protected; pushes need admin bypass (`bypass_mode: always`, MF-14).
- **`ctx_execute`/`ctx_batch` fail** with `context.db schema is version 10, expected 6` (intermittent). Workaround: put build commands in a `/tmp` script and run the script through the shell tool; the shell intercepts literal `mvn` commands.
- **Serialize shell harness runs** with `flock /tmp/test-graph-harness.lock`: concurrent runs produced a transient `R2 affected.sh run crashed`.
- **Parallel subagents**: use one git worktree per workstream (`git worktree add <path> -b ws/<name> HEAD`) and tell each agent to use absolute paths; they may edit the main tree if not explicit. Check `git status` in both before consolidating.
- **Docs-only rule**: `SPEC.md` must never be modified; `PLAN.md` only checkbox lines when a correction is unambiguous.
- `run.sh` still single-file launches `TestGraph.java` (`run.sh:34`), even though the scheduler is a compiled Maven module.

## 8. Where the details are

- `HANDOFF.md` (this file): state, open work, next steps.
- `STATUS.md`: per-milestone state, live validation block, the 2026-12-14 batch table, next actions.
- `OPEN-FINDINGS.md`: MF register with evidence and statuses.
- `TRACEABILITY.md`: SPEC -> PLAN -> TEST mapping; §5 gap rows, §6 milestone coverage.
- `BASELINE.md`: architecture, index metrics, CI timings.
- `VALIDATION-PROTOCOL.md`: pre-registered M5 corpus, sampling and bound rules.
- `ARCHITECTURE-FLOWS.md`: workflow and data-flow diagrams.
- `SPEC.md` / `PLAN.md`: normative documents (read-only).
