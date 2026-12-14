# Test-Graph Baseline (M0)

Frozen snapshot of the existing selective-test infrastructure, taken before any
scheduler change.

- **Branch:** `task/test-class-graph-phase0`
- **Commit:** `3faa5f1e7b5` (2026-09-14)
- **Purpose:** satisfy M0 of `PLAN.md`; every later milestone builds on this.
- **Method:** source inspection of `tools/test-graph/`, `dspace-test-trace/`,
  `pom.xml` and `.github/workflows/`; test-class counts measured with
  `split-tests.sh` on this checkout.

## 1. Components and responsibilities

| Component | Responsibility | Size |
| --- | --- | --- |
| `tools/test-graph/TestGraph.java` | Single-file tool: static graph, reflection sites, config refs, index build, impact query, line refine, validate, aggregate | 2,580 lines |
| `tools/test-graph/run.sh` | Resolves JaCoCo core, ASM (+ tree/commons), SQLite JDBC from `~/.m2`; runs `TestGraph.java` | 34 lines |
| `tools/test-graph/affected.sh` | Turns a git diff into `ut.csv` / `it.csv` (+ `force_full` marker) | 241 lines |
| `tools/test-graph/phase-all.sh` | Sequential repo-wide index build (all modules) + aggregate | 96 lines |
| `tools/test-graph/phase-module.sh` | One module + one shard (or explicit test subset) → partial index | 178 lines |
| `tools/test-graph/split-tests.sh` | Enumerates test classes, classifies UT/IT, writes round-robin shards | 103 lines |
| `tools/test-graph/pipeline-lib.sh` | Shared `jacoco_version`, `BLAST_RE`, `INERT_RE` | 33 lines |
| `tools/test-graph/tests/run-local-checks.sh` | Network-free regression harness for pipeline fixes | ~1,023 lines |
| `dspace-test-trace` | JUnit Platform listener `PerTestCoverage`: per-test JaCoCo dump via JMX | 166-line listener |
| `pom.xml` profile `test-class-graph` | Attaches JaCoCo agent (`output=none,jmx=true`) to Surefire and Failsafe; adds listener + JUnit Platform launcher | POM |

`TestGraph` commands: `static`, `reflection`, `reflection-resolve`, `config`,
`build`, `refine`, `impacted`, `validate`, `aggregate`.

`dspace-test-trace` writes `target/per-test/<Class>.<method>__<N>.exec`. The
invocation suffix is deterministic across builds, so merge-patch unions the same
key instead of growing the index. Without the JaCoCo agent the listener is a
no-op.

## 2. Current data flow

### Index maintenance (weekly / per merge)

```text
mvn -Ptest-class-graph test|verify
  └─ JaCoCo agent + PerTestCoverage listener
       └─ target/per-test/<Class>.<method>__N.exec
            └─ TestGraph build  (+ static edges + config refs)
                 └─ <module>/target/test-graph/impact-index.sqlite (partial)
                      └─ TestGraph aggregate
                           └─ root-index.sqlite + built-from.txt
                                └─ GitHub artifact `impact-index`
```

### PR selection (per pull request)

```text
git diff base...head (ADMRT, no renames)
  └─ affected.sh
       ├─ changed Java  → refine --diff (line-level) + reflection-resolve + impacted --bean
       ├─ cfg/properties/yml → impacted --configfile
       ├─ Spring XML    → impacted --beanfile
       └─ other XML     → refine --configfile (degrades to impacted)
            └─ ut.csv / it.csv / force_full
                 └─ mvn -Dtest=<ut> -Dit.test=<it>   (or fallback arm)
```

## 3. SQLite schema (current)

Created in `TestGraph.java` (`build` and `aggregate`). There is **no schema
version column or `PRAGMA user_version`**; `meta` only holds
`reflection_model=1`.

| Table | Columns | Purpose |
| --- | --- | --- |
| `cov_test` | `id INTEGER PK`, `name TEXT` | Test identity (`Class.method__N` or class) |
| `cov_class` | `id INTEGER PK`, `name TEXT` | Covered class identity |
| `cov_data` | `class_id INTEGER PK`, `blob BLOB` | Deflated, delta-encoded per-class line coverage per test |
| `class_refs` | `from_c`, `to_c`, `kind` | Static class→class edges (ASM) |
| `property_refs` | `from_c`, `key`, `kind` | Class→property references |
| `bean_refs` | `from_c`, `ref`, `kind` | Class→Spring bean references |
| `config_keys` | `file`, `key` | Config file→property keys |
| `bean_decls` | `file`, `bean_type`, `bean_id` | Spring bean declarations |
| `property_impact` | `key`, `test` | Property→test impact |
| `config_consumers` | `file`, `class` | Curated XML config→consumer class map |
| `reflection_sites` | `owner`, `kind`, `target` | Reflection/ServiceLoader sites (added when present) |
| `meta` | `k TEXT PK`, `v TEXT` | `reflection_model=1` |

Compatibility is structural: `reflection-resolve` exits `3` when
`reflection_sites` is absent, which forces the full reactor. Any other schema
drift is undetected.

`cov_data` encoding (from `README.md`): `repeat { varint(testId-lastTestId);
varint(nLines); nLines × varint(line-prevLine) }`, then deflate. `impact`
(class→tests) is derived at query time by reverse BFS over `class_refs`; it is
not stored.

## 4. Workflow execution matrix

| Workflow | Trigger | Jobs | Publishes | Role |
| --- | --- | --- | --- | --- |
| `impact-index.yml` | weekly schedule (Mon 03:00 UTC), `workflow_dispatch` | `plan` → `assemble` → `build` (matrix module×shard) → `merge` | `impact-index` artifact (90-day retention) | Full baseline rebuild |
| `merge-patch.yml` | push to `main` or `task/test-class-graph-phase0`, `workflow_dispatch` | `patch` | updated `impact-index` artifact | Incremental baseline update |
| `test-affected.yml` | `pull_request` | `affected-tests` (timeout 360 min) | `affected-tests` artifact (14 days) | PR gate |
| `build.yml` | weekly schedule, `workflow_dispatch` | `tests` matrix (Unit / Integration, JDK 21, rerun flaky ×2) + `codecov` | Surefire/Failsafe + coverage artifacts | Legacy full build, not the PR gate |
| `tooling-checks.yml` | `pull_request`, push | shell syntax, workflow YAML parse, `run-local-checks.sh` | — | Tooling regression gate |
| `gate-integrity.yml` | `pull_request_target` (opened, synchronize, reopened, edited) | `gate-integrity` (timeout 5 min) | — | Rejects PRs that modify the test pipeline/gate itself; runs from the base branch and never executes PR code |

Shard counts in `impact-index.yml`: `dspace-api` 6, `dspace-server-webapp` 8,
`dspace-oai` 2, all other modules 1.

### `impact-index.yml`

- `build` cells run `phase-module.sh`; `fail-fast: false`; a shard's test
  failure does not fail the job (partial index is still produced).
- Uses `mvn -o -B` after `assemble` warms the Maven cache.
- `merge` runs `aggregate`, validates, records the source commit, uploads.

### `merge-patch.yml`

- Downloads the newest baseline (full or previous patch), reads
  `built-from.txt`.
- Exits early (keeping the prior baseline) when `built-from.txt` is missing or
  equals the pushed SHA.
- Runs `affected.sh` for `<built-from>...HEAD`, then only those tests under
  `test-class-graph`.
- Builds per-module delta partials with `phase-module.sh --skip-tests`, then
  `aggregate --db baseline --db2 delta...` (conservative union). On a
  blast/full-reactor run (`prune=1`) the fresh deltas are the complete index:
  the prior baseline is not merged and stale test keys are pruned against the
  compiled `test-classes`; a narrowed run always merges onto the baseline.
- A failing affected test logs `!!` and then **fails the job** (`exit 1` in the
  run step). The delta build, aggregate, validation, `built-from.txt` update and
  artifact upload are skipped, so the previous baseline stays in place. The
  workflow's own header comment (lines 18–20) still says failures are
  "coverage loss, not merge blockers"; that comment is stale and the code is
  authoritative. Merging coverage after a failed test run would contradict
  SPEC §10 ("index maintenance must remain separate from functional test
  success"; a successful index update must never turn a failed test run into a
  green gate). The executed behavior honors §10.

### `test-affected.yml` (fallback arms, in order)

1. No baseline index → full reactor UT+IT (`install -P-assembly`).
2. `BLAST_RE` match (`pom.xml`, `dspace/config/`, `dspace-test-trace/`, `src/`,
   `.github/`, `.mvn/`, `tools/`, Dockerfile/docker-compose, `checkstyle.xml`) →
   full reactor UT+IT.
3. `force_full` (unresolvable reflection) → full reactor UT+IT.
4. UT and IT selected → `-Dtest=<ut> -Dit.test=<it>`.
5. UT only → `-Dtest=<ut>`, IT skipped.
6. IT only → `-Dit.test=<it>`, UT skipped.
7. Empty selection:
   - docs-only (`INERT_RE`) → exit 0;
   - unclassified non-doc file → full reactor;
   - otherwise install reactor, then full UT+IT suites of touched modules.

Backstops: zero Surefire/Failsafe reports → fail; every named selected class
must have a `TEST-<fqcn>.xml` report → fail.

Baseline lookup tries the PR base branch first, then `main`, across
`impact-index.yml` and `merge-patch.yml`, choosing the newest run that actually
carries the artifact.

## 5. Existing contracts to preserve

- **`affected.sh` output:** `ut.csv`, `it.csv` (comma-separated simple class
  names), optional `force_full`; non-zero exit on tool errors, bad output lines,
  or unreadable diff. UT/IT classification is by simple class name
  (`IT*`, `*IT`, `*ITCase` → IT).
- **`phase-module.sh`:** tests run before `static`/`reflection`/`config`/`build`
  (compiled classes must exist); test failures are recorded but never abort the
  index build; a run that should produce `.exec` files but produces none exits
  non-zero; `--skip-tests` reuses existing execs for delta builds.
- **`split-tests.sh`:** mirrors Surefire/Failsafe default includes; skips inner
  and `Abstract*` classes; fails when an annotation-bearing class matches
  neither include pattern.
- **`aggregate`:** unions coverage and never drops rows by default; global
  test/class namespace is deduplicated. Exception: with `--test-classes` it
  prunes test keys whose compiled class no longer exists (G6, used by
  merge-patch on full-reactor runs), so stale rows can be dropped by design.
- **Maven filtering:** `-DskipUnitTests=false` + `-Dtest=`; 
  `-DskipIntegrationTests=false` + `-Dit.test=`. Surefire/Failsafe 3.5.3.
- **Index maintenance is separate from test success:** a failed test run must
  not turn into a green PR gate.

## 6. Regression fixtures

`tools/test-graph/tests/run-local-checks.sh` is network-free and runs in
`tooling-checks.yml`. Covered areas:

- F3: changed test-file provenance in `affected.sh`.
- F5: `run.sh` friendly error when `~/.m2` is missing.
- F6: zero-report backstop extracted from the real workflow.
- S2/S8: diff exposes renames (both sides) and typechanges.
- S5: `BLAST_RE` covers the build/test surface, not docs.
- S4: every named selected class must produce a report.
- S10: merge-patch must not skip (and advance `built-from`) for a non-doc change.
- S9: a tool exiting non-zero with no stderr must not yield a silent empty set.

The harness at HEAD (`e28495bc508`) runs the areas above plus
R0–R3 (reflection safety net, string/border analysis, method-level refine
wiring, dynamic-dispatch edges), S7 (per-invocation coverage keys),
S12 (unsharded annotation-bearing test classes), S14 (actions pinned by commit
SHA), S1 (gate-integrity + CODEOWNERS), G6 (stale test-key pruning), SQL
(migrations force the full reactor) and AC01/AC02 (M6 flag-off compatibility and
plan-step mapping). `run-local-checks.sh` reports 207 PASS lines, 0 FAIL and
exit 0 (2026-12-14; see §7).

## 7. Baseline metrics

### Test classes on this checkout (`split-tests.sh`, shard 1/1)

| Module | UT | IT |
| --- | --- | --- |
| `dspace-api` | 150 | 81 |
| `dspace-server-webapp` | 34 | 224 |
| `dspace-services` | 18 | 0 |
| `dspace-oai` | 5 | 0 |
| `dspace-saml2` | 3 | 0 |
| `dspace-iiif`, `dspace-rdf`, `dspace-sword`, `dspace-swordv2` | 0 | 0 |
| **Total** | **210** | **305** |

**515 test classes** total (heuristic classification by file name, same rule
the sharding uses).

### Published `impact-index` artifacts (measured from the artifacts, 2026-12-13)

Both artifacts come from `vins01-4science/DSpace`. The legacy one is the schema
described in §3; the format-v1 one is what the current consumer accepts.

| Metric | Legacy (run `37292277650`) | Format v1 (run `49113938816`) |
| --- | --- | --- |
| `root-index.sqlite` size | 18,579,456 bytes (≈18.6 MB; 17.7 MiB) | 51,650,560 bytes (≈51.7 MB; 49.3 MiB) |
| `built-from.txt` | `3faa5f1e7b587db6bf3074b52de4d172f049a0ae` | `9d7ce0099f3` |
| `cov_test` rows | 5,857 | 5,184 |
| `class_refs` rows | 14,857 | 27,975 |
| `PRAGMA user_version` | 0 | 1 |
| `meta` | `reflection_model=1` only | `format_version=1`, `source_commit=9d7ce0099f3`, `content_hash=71578f8337e4cca0fb237f9b41497fbf5ff654afd9cf704a55b793503c7a7266` |

The legacy artifact was downloaded with
`gh run download 37292277650 -n impact-index`; it was produced by
`Impact Index (baseline)` at head `3faa5f1e7b5` on 2026-10-05.

The format-v1 artifact was produced by run `49113938816` (`Impact Index
(baseline)`, SUCCESS, ~16 min) at tip `9d7ce0099f3`, after Actions was
re-enabled on the fork around 13:10 UTC on 2026-12-13.

Consumer check against the format-v1 artifact: `affected.sh` on a
`HEAD~5..HEAD` diff exits 0 with no `force_full` marker and a valid UT
selection; `impacted --file ItemServiceImpl.java` exits 0 and returns 4,512
tests. The PR gate accepted it on PR #26 (run `49119540425`, SUCCESS 4m31s):
31 reactor modules, selective UT-only arm, no fallback arm, 1 test / 0
failures in 2.9s. The selective IT path is verified on PR #29 (run
`49122750106`, SUCCESS 4m53s, 1 IT selected, 2 tests green, no fallback). A
Test Affected run on PR #25 (run `49114358378`) completed with failure after
40:59 min on the legacy baseline, after a full-reactor fallback (2 test
failures). Merge-patch and the full-suite fallback path remain unverified (see
`STATUS.md`).

The legacy artifact has no `meta.format_version`/`source_commit`/`content_hash`,
so the current consumer exits 3 and the PR gate falls back to the full reactor
until it uses a format-v1 baseline (see `OPEN-FINDINGS.md` MF-11). The schema
described in §3 is the legacy schema at the baseline commit; the current index
format is summarized in `STATUS.md`.

### Not yet measured (requires CI run history)

Measured so far: baseline rebuild ~16 min, Tooling checks 2m9s / 3m21s,
selective Test Affected 4m31s (PR #26, run `49119540425`) and full-reactor
Test Affected fallback 40:59 min (PR #25, run `49114358378`, completed with
failure: legacy baseline rejected, 2 test failures).

Added 2026-12-14 (Actions history, `vins01-4science/DSpace`):

| Workflow | Run | Wall clock |
| --- | --- | --- |
| Test Affected, UT selective | `49119540425` | 4m31s |
| Test Affected, IT selective | `49122750106` | 4m53s |
| Test Affected, plan generation (1 candidate) | `49238557339` | 3m34s |
| Test Affected, rollback (plan off) | `49239443796` | 5m10s |
| Shadow replay (36-min job timeout not hit) | `49239263881` | 36m15s |
| Merge patch | `49122315312` | 64m02s (patch job 51m53s) |

Still missing:

- Fallback frequency across PR runs.
- Cost of the 2.78× artifact-size growth on upload/download time and quota.
- First-feedback time per phase (job-level durations only, no step breakdown).

The local regression harness is not blocked. At HEAD `a25a9415455`,
run sequentially on 2026-12-14 (exit code in parentheses):

| Command | Last result |
| --- | --- |
| `bash tools/test-graph/tests/run-index-checks.sh` | 167 passed, 0 failed (0) |
| `bash tools/test-graph/tests/run-spring-annotation-checks.sh` | 8 passed, 0 failed (0) |
| `bash tools/test-graph/tests/run-module-identity-checks.sh` | 41 passed, 0 failed (0) |
| `bash tools/test-graph/tests/run-plan-ci-checks.sh` | 51 passed, 0 failed (0) |
| `bash tools/test-graph/tests/run-shadow-workflow-checks.sh` | 57 passed, 0 failed (0) |
| `bash tools/test-graph/tests/run-local-checks.sh` | ALL LOCAL CHECKS PASSED, 359 PASS lines (0) |
| `bash tools/test-graph/tests/run-merge-patch-checks.sh` | merge-patch probe: all checks passed (0) |

The scheduler JUnit suite has 578 tests with 0 failures, 0 errors and 0 skips
(`mvn -f tools/test-graph/pom.xml test`, merged tree 2026-12-14). Running the
three harnesses concurrently produced one transient `R2 affected.sh run
crashed` in an earlier pass; the root cause was not
investigated and it is not reproduced by sequential runs. G6 passes in the
current worktree.

## 8. Gap analysis against `SPEC.md`

Already present:

- Per-test coverage via `dspace-test-trace` + JaCoCo; ASM dependency analysis;
  SQLite compact index; incremental merge; line-level `refine`; UT/IT
  separation; blast-radius and reflection fallbacks; touched-module fallback;
  PR-gate backstops; regression harness.

Delivered since this snapshot (in tree; integration varies) or still missing:

| Gap | Milestone | Status at `e28495bc508` |
| --- | --- | --- |
| `ExecutionPlan` / `ExecutionCandidate` / `ExecutionWave` model and validation | M1 | Delivered and unit-tested (`ExecutionPlanModelTest`, `PlanValidatorTest`, `PlanSerializerTest`). |
| Wave-based speculative scheduler, dedup, monotonic merge, Maven adapter | M2 | Delivered in tree (`SpeculativeScheduler`, `WaveExecutor`, `MavenTestRunner`); not wired into `affected.sh`. |
| `TestExecution` / `TestHistory` tables, risk scoring | M3 | Delivered; not used by scheduling. |
| Worker pool, resource locks, report aggregation | M4 | `WorkerPool`, `ResourceDescriptor`, `ResourceLockManager`, `ModuleExecutionGroup` delivered; not integrated. No `ReportAggregator`: `MavenTestRunner` parses per-class reports. |
| Metrics (precision/recall/fallback), shadow mode | M5 | `MetricsReport`, `MetricsCollector`, `RecallStatistics`, `ShadowComparison`, `CorpusManifest` delivered; not integrated, no replay run. |
| Wave integration in `test-affected.yml` | M6 | Plan artifact behind the default-off `TEST_GRAPH_PLAN` flag; the legacy arms still decide what runs. |
| Schema version marker / compatibility check beyond `reflection_sites` | M1 (plan) + M3 (DB) | Delivered: `meta.format_version=1` + exit-code-3 contract for legacy/mismatched indexes. |

## 9. M0 Definition of Done status

- [x] Existing components, data flow, schema, workflows and contracts documented.
- [x] Regression fixture inventory recorded.
- [x] Local test-class baseline measured (515 classes: 210 UT / 305 IT).
- [ ] Representative CI execution times recorded from Actions history.
- [ ] Analysis-vs-bootstrap time measured per module and test type (Phase 2 gate input).
- [ ] Recall and selection ratio of the current selector measured by historical replay.
- [ ] Packaging model for `tools/test-graph/` decided (multi-file Java on JDK 21 needs compilation).
- [ ] Savings target and Phase 2 go/no-go criteria defined.
- [x] `run-local-checks.sh` executed green on a machine with the tool jars
  (at `e28495bc508`, 2026-12-13: ALL LOCAL CHECKS PASSED, 204 PASS lines;
  `run-index-checks.sh` 167 passed, `run-spring-annotation-checks.sh` 8 passed;
  see §7).

Status 2026-12-13: the M1–M6 code exists in `tools/test-graph` (merged at
`e28495bc508`) while CI timings, recall, packaging and the savings target
remain open, so the M0 gate above is not formally closed
(`OPEN-FINDINGS.md` MF-05).

M1 does not start until every unchecked item above is closed (see PLAN M0).
