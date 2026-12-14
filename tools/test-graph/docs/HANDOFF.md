# Handoff - DSpace Test-Graph / Selective Test Execution

- **Date:** 2026-12-14
- **Repository:** `/home/vins/dev/projects/DSpace7/dspace-tcg-phase0`
- **Branch:** `task/test-class-graph-phase0` (fork default branch, protected)

## 1. State

- **Branch:** `task/test-class-graph-phase0`, upstream `vins-fork/task/test-class-graph-phase0` (`git@github.com:vins01-4science/DSpace.git`). The checkout also has `origin` = 4Science/DSpace and `DSpace` = upstream DSpace/DSpace; do not confuse them.
- **Tips:** remote `vins-fork` = `3e99084eac7`; local HEAD = `6c1cab9aa63` (2 docs commits ahead: `e0b6e52` architecture flows, `6c1cab9` live PR validation) plus this handoff commit.
- **Working tree:** clean except untracked root notes `A2-REFERENCES.md`, `ROUND3-ADVERSARIAL-REVIEW.md`, `ROUND4-FIX-PLAN.md` (user work; do not delete).
- **Last verification** (on the merged tree; not re-run in this docs pass):
  - `mvn -f tools/test-graph/pom.xml test` -> **525 tests**, 0 failures, 0 errors, 0 skipped (37 test classes; corroborated by `tools/test-graph/target/surefire-reports`: tests=525 failures=0 errors=0 skipped=0).
  - `bash tools/test-graph/tests/run-local-checks.sh` -> **ALL LOCAL CHECKS PASSED**, 207 PASS lines, 0 FAIL, exit 0.
  - `bash tools/test-graph/tests/run-merge-patch-checks.sh` -> all checks passed.
- **Re-run them** (sequentially, never concurrently):
  ```bash
  mvn -f tools/test-graph/pom.xml test
  bash tools/test-graph/tests/run-local-checks.sh
  bash tools/test-graph/tests/run-merge-patch-checks.sh
  ```
- **Docs caveat:** STATUS.md, TRACEABILITY.md and OPEN-FINDINGS.md contain text measured at earlier tips (`a25a9415455`, `9d7ce0099f3`). This handoff reconciles them with the live validation of 2026-12-14; where they disagree, the live run evidence wins.

## 2. Validated live vs not validated

| Item | Validated where | What remains |
| --- | --- | --- |
| Selective UT path | PR #26, run `49119540425`: format-v1 baseline, 1 UT, no fallback | - |
| Selective IT path | PR #29, run `49122750106`: 1 IT, 2 tests, no fallback | - |
| Plan generation | PR #36, run `49238557339`: 1 candidate, `fallbackReason=NONE` | - |
| Plan consumer (M6) | PR #36: `ExecuteCommand` ran the candidate (DONE, 5835 ms), published `execution-results` + `execution-metrics` | IT/Failsafe plan group; failure policy (all groups run, gate fails) never exercised live |
| Rollback | PR #36, run `49239443796`: flag false -> plan steps skipped, legacy path green | - |
| Shadow replay (M5) | PR #36, run `49239263881`: report published; 2 full-suite failures classified flaky on rerun, 0 unexplained; bound **NOT met** (0 counted failure events, corpus floor unmet) | A registered corpus and a met 99% Clopper-Pearson bound |
| Provenance fail-closed | PR #36: baseline built from a dropped commit -> full suite (correct) | Union diff exercised only by harness M6-PROV, not a real shallow clone |
| Actions policy | fixed: `allowed_actions` `local_only` -> `selected` (GitHub-owned + `docker/*` + the third-party patterns the workflows use) | - |
| Merge-patch pickup, v1 baseline | not validated | MF-11 |
| Full-suite fallback pickup, v1 baseline | not validated | MF-11 |
| IT resource collisions (AC08) | not validated | M4 DoD `PLAN.md` L329 |
| Recall over the corpus (M5 DoD) | not validated | `PLAN.md` L382 |
| History in CI (`--history`) | not validated | MF-19 |

## 3. Missing vs PLAN

Unticked lines in the current `PLAN.md` (nothing is ticked in this pass).

**M0 - gate, OPEN (MF-05)**
- L68 baseline execution times: some timings are in BASELINE §7 (rebuild ~16 min, selective UT 4m31s, IT 4m53s, full-reactor fallback 40:59); merge-patch wall clock, first feedback and fallback frequency are missing. Close: a timing sweep of Actions history into BASELINE §7.
- L69 analysis time vs Maven/Spring/DB bootstrap per module/type: no report. Close: measure on a representative module set.
- L70 recall/selection-ratio baseline by replay: not measured. The M5 replay harness exists; the corpus does not. Close: run the registered corpus.
- L71 packaging model decision: `tools/test-graph/pom.xml` exists and CI builds it, but `run.sh:34` still single-file launches `TestGraph.java` and no decision record exists. Close: write the decision record.
- L72 savings target and Phase 2 go/no-go: absent. Close: user decision.
- DoD L92 ("M1 does not start until L68-L72 close"): violated, M1-M6 shipped. Close: close the items or record an explicit exception (user decision).

**M1**
- L104 implement the M0 packaging model: blocked on L71.
- L105 `(module, FQCN)` consumed directly from `TestGraph`: `PlanCommand` reads the `ut-fqcn.csv`/`it-fqcn.csv` sidecars and the workflow re-derives modules with `find`. Close: a `TestGraph` plan command or module identity in the index.

**M2 - Phase 2**
- L179 fast selection, L180 deep selection, L181 risk-enrichment selection, L182 asynchronous analysis orchestration. L181 is partly there (`RiskEnrichmentStage` ranks waves), but selection itself is absent. Close: Phase 2 work; the plan consumer currently feeds all waves at once.

**M3**
- No unticked lines. Remaining, not a PLAN line: `test-affected.yml` does not pass `--history`, the criticality source is undecided, and history survival across the weekly index rebuild is unwired (MF-19).

**M4 - Phase 2**
- L298 identify shared IT resources: `ResourceResolver` has no production implementation. Close: model DSpace IT resources (DB schema, ports, filesystem, services) per test.
- L304 preserve reproducible execution plans: pool dispatch is unit-tested; no parallel CI run proves reproducibility. Close: a parallel run with isolated `target/` dirs (and `-T` where safe).
- DoD L329 no resource collisions in the IT validation suite: no suite exists. Close: a collision IT suite driving `WorkerPool` + `ResourceLockManager`.

**M5**
- No unticked lines, but DoD L382 is unmet: 0 unexplained false negatives and a 99% Clopper-Pearson lower bound over the corpus. Close: corpus manifest, replay, published report (the mechanism already ran on PR #36).

**M6**
- L409 validate baseline provenance (source, branch, `built-from`): `built-from` shape/ancestry and fail-closed are implemented (MF-16), but artifact source and branch are not validated and there is no dedicated test. Close: check `meta.source_commit` against `built-from` and test it.
- L415 preserve incremental index maintenance: merge-patch runs, but v1-baseline pickup is unverified (MF-11).
- L417 add workflow-level timeouts: job-level timeouts exist (360 min test-affected/merge-patch/shadow, 20 min tooling), the plan/execute steps have no step-level timeout.
- L418 validate cancellation and retry: no concurrency/cancellation test.

## 4. Missing vs SPEC

PARTIAL/MISSING only. Row-level table: TRACEABILITY §5; "now" = changed by the 2026-12-14 live runs.

**§2/§3**
- §2-F2 PARTIAL: no Maven module dependency model; module re-derived by `find`.
- §2-F5 PARTIAL: fast/deep selection and async orchestration absent (M2 L179-L182).
- §2-F6 PARTIAL: pool/locks only in `WaveExecutor` overloads; `ExecuteCommand` is sequential; no production resolver.
- §2-F7 PARTIAL: history ranks waves only via `ExecuteCommand --history`, which the workflow does not pass.
- §2-F9 PARTIAL: shadow metrics exist, no measured recall or savings.
- §2-NF1 PARTIAL: AC01 probe only, no live flag-off run.
- §2-NF5 PARTIAL: no reproducibility check under parallelism.
- §2-NF7 PARTIAL: now metrics/results published behind the flag (PR #36); no per-test durations, and selection reasons live only in the plan artifact.
- §3-P1 PARTIAL: plan path flag-gated, shadow recall unproven.
- §3-GATE MISSING: M0 measurements, shadow results, savings target (MF-05).
- §3-P2 PARTIAL: Phase 2 primitives integrated in scheduler/`WaveExecutor`, none enabled in the pipeline.

**§4/§5**
- §4.1-MD MISSING: no Maven module dependency analysis.
- §4.2-TM PARTIAL: module not in the index or `TestGraph` output.
- §4.2-HIST PARTIAL: retention caller-owned; no survival across the rebuild.
- §4.2-RES PARTIAL: no production resolver.
- §4.4-EXEC PARTIAL: now plan consumer ran live once (PR #36); failure policy not live.
- §4.4-MONO PARTIAL: Phase 2.
- §4.5-REP PARTIAL: now reports published behind the flag; one shadow report; no corpus.
- §4.6-1 PARTIAL: module comes from the workflow, not `TestGraph`.
- §4.6-2 PARTIAL: now the plan consumer runs Maven when the flag is on; legacy arms still own the selection.
- §5.2-RISK PARTIAL: service-criticality source undecided.
- §5.3-PRIO PARTIAL: formula implemented, not enabled in CI.
- §5.4-FB PARTIAL: dependency-analysis failure aborts instead of full fallback; plan-level fallback not in the execution path.

**§7/§8**
- §7-HIST PARTIAL, §7-ENT PARTIAL: Phase 2 entities not integrated.
- §8-SBT PARTIAL: `properties=` not modeled.
- §8-DPS PARTIAL: deliberate global wildcard.
- §8-CFGCLASS PARTIAL: no Spring-specific end-to-end selection fixture.
- §8-MIG PARTIAL: `.sql` now forces the full reactor (MF-03); no migration-to-test mapping.

**§9/§10**
- §9-WORKERS/UTIT/MAXCONC PARTIAL: pool overloads exist; `ExecuteCommand` sequential; the gate configures no pool.
- §9-RES PARTIAL: locks integrated; shared IT resources unidentified; no resolver injected.
- §9-AGG PARTIAL: `ReportAggregator` unit-tested; no live parallel aggregation.
- §9-ISO PARTIAL: no `-T`, no reproducibility run.
- §10-PR3 PARTIAL: plan off by default.
- §10-PR4 PARTIAL: now plan read and executed when `TEST_GRAPH_PLAN` is on (PR #36), never as sole gate.
- §10-PR5 PARTIAL: now metrics artifact published live once.
- §10-PR6 PARTIAL: now shadow workflow ran once (PR #36).
- §10-P2 PARTIAL: Phase 2 not enabled in CI.
- §10-IDX PARTIAL: merge-patch publication decoupled (MF-04); v1 pickup unverified.

**§11/§12/§13**
- §11-METRICS PARTIAL: 13 metrics computed, published once; durations are Maven-process durations per group.
- §11-RECALL PARTIAL: no measured recall.
- §11-SHADOW PARTIAL: now one shadow run, no corpus.
- §11-GT PARTIAL: classification implemented, one live replay only.
- §11-MDEF PARTIAL: selection ratio not gated.
- §11-STAT PARTIAL: CP bound computed/tested, never published from a corpus.
- §11-CORPUS PARTIAL: protocol, manifest schema and replay harness exist; no manifest file.
- §11-COST PARTIAL: sample/cap/timeout configured in `shadow-validation.yml`, not exercised over a month.
- §11-GATE PARTIAL: nothing enforced.
- AC02 PARTIAL: index fixture + `ac02` probe, no PR end-to-end fixture.
- AC03 PARTIAL: cross-module assertions, no end-to-end fixture.
- AC04 PARTIAL: now the UT plan group ran live (PR #36); Failsafe/IT plan path not live.
- AC05 PARTIAL: Phase 2, no async orchestration.
- AC06 PARTIAL: Phase 2; widening rule unit-tested only.
- AC07 PARTIAL: plan-level fallback absent; dependency-analysis failure aborts.
- AC08 PARTIAL: locks in `WaveExecutor`; no production resolver/locks, no IT collision suite.
- AC09 PARTIAL: now metrics published live; durations per Maven group, not per test.
- AC10 PARTIAL: now one shadow replay; no full-suite comparison over a corpus.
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
- **MF-10 OPEN:** M2 residuals - re-entrant drain untested, 300 ms timing test, `catch (Throwable)` masks VM errors as FAILED, uninterruptible drain lock.
- **MF-11 OPEN:** format-v1 pickup verified only for selective UT/IT; merge-patch and full-suite fallback unverified.
- **MF-20 OPEN:** shadow validation on `synchronize` races the selective artifacts (measures nothing unless re-triggered); fix: `workflow_run` trigger.
- **Residuals on FIXED/FIXED-IN-TREE:** MF-02 (group-level durations), MF-08 (merge-patch mirror drift untested), MF-09 (live verified on PR #36, register not updated), MF-14 (repository-admin bypass on the protected branch), MF-16 (`merge-patch.yml` still diffs from `built-from` alone), MF-18 (no independent provenance check), MF-19 (history not passed in CI).

## 6. Next steps in order

**Now**
1. **[agent]** Register the replay corpus: write `tools/test-graph/corpus-manifest.json` per VALIDATION-PROTOCOL §3 (>= 300 PRs), then re-add the `shadow` label on a sampled PR: `gh pr edit <PR> --add-label shadow`. Depends on full-suite reference results.
2. **[agent]** Fix MF-20: trigger shadow validation from Test Affected completion (`workflow_run`) instead of `pull_request` `synchronize`; then `bash tools/test-graph/tests/run-local-checks.sh`.
3. **[user decision]** Close the M0 gate (packaging, savings target, go/no-go) and record it in BASELINE.md / PLAN M0. Timing sweep: `gh run list --repo vins01-4science/DSpace --workflow=test-affected.yml --limit 20` and `gh run view <id> --repo vins01-4science/DSpace --json createdAt,updatedAt,jobs`.
4. **[agent + user]** M4: identify shared IT resources, implement a production `ResourceResolver`, inject locks in `ExecuteCommand`, add the collision IT suite; verify with `mvn -f tools/test-graph/pom.xml test`.
5. **[agent]** MF-11: on a throwaway PR with a format-v1 baseline, run `merge-patch.yml` and a forced full-suite fallback; inspect the artifacts.

**After that**
6. **[agent]** Wire `--history` into the plan step (needs a persisted history file): `ExecuteCommand ... --history <file> --retention <keep,days>`.
7. **[agent]** M6 L418: add a concurrency group / cancellation-retry test for the plan path; L417: step-level timeout on plan/execute.
8. **[user decision]** Only after the recall bound is met: set repository variable `TEST_GRAPH_PLAN=true` and make the plan the sole gate.
9. **[agent, lower priority]** Maven module dependency model (§4.1-MD), module identity from `TestGraph` (§4.2-TM), `.ftl` and other unclassified resources, dependency-analysis failure -> full-suite fallback.

## 7. Traps and environment rules

- **Never `-pl` for DSpace reactor builds/tests**: the test environment is only generated by the root reactor. Run `mvnd` from the repo root. The scheduler module has its own pom: `mvn -f tools/test-graph/pom.xml test`.
- **DSpace ITs on JDK 21**: add `-Djava.security.manager=allow` to `-Dtest.argLine`; never name a `@Before` method `setUp()` in a subclass of `AbstractIntegrationTestWithDatabase` (it overrides the base method).
- **@author convention**: every new Java file gets `@author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)`.
- **Protected paths**: `tools/`, `.github/` and `pom.xml` trigger `gate-integrity` and code-owner review. The branch is protected; pushes need admin bypass (`bypass_mode: always`, MF-14).
- **`ctx_execute`/`ctx_batch` fail** with `context.db schema is version 10, expected 6` (intermittent; `ctx_doctor` suggested). Use the shell tool.
- **Shell intercepts `mvn` commands**: put the command in a `/tmp` script with output redirected to a log, then read only the summary.
- **Subagents may edit the main tree** even when told to use a worktree: check `git status` in both before consolidating.
- **Run harnesses sequentially**: concurrent runs produced a transient `R2 affected.sh run crashed`.
- **Docs-only rule**: `SPEC.md` must never be modified; `PLAN.md` only checkbox lines when a correction is unambiguous.
- `run.sh` still single-file launches `TestGraph.java` (`run.sh:34`), even though the scheduler is a compiled Maven module.

## 8. Where the details are

- `HANDOFF.md` (this file): state, open work, next steps.
- `STATUS.md`: per-milestone state, live validation block, next actions.
- `OPEN-FINDINGS.md`: MF register with evidence and statuses.
- `TRACEABILITY.md`: SPEC -> PLAN -> TEST mapping; §5 gap rows, §6 milestone coverage.
- `BASELINE.md`: architecture, index metrics, CI timings.
- `VALIDATION-PROTOCOL.md`: pre-registered M5 corpus, sampling and bound rules.
- `ARCHITECTURE-FLOWS.md`: workflow and data-flow diagrams.
- `SPEC.md` / `PLAN.md`: normative documents (read-only).
