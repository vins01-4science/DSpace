# Test Architecture Flows

- **Date:** 2026-12-14
- **Repository:** `/home/vins/dev/projects/DSpace7/dspace-tcg-phase0`, branch `task/test-class-graph-phase0`
- **Scope:** the CI workflows under `.github/workflows/` and the test-graph pipeline under `tools/test-graph/` at HEAD.
- **Method:** every node and condition below was checked against the workflow, script or class named next to it. `STATUS.md` prose is context only: where it disagrees with the workflow files, the workflow files win.

## Orientation

Test-Graph decides which tests a change can break and runs only those, with a SQLite impact index as its memory and the full suite as its safety net. Two maintenance workflows keep that index fresh (a weekly full rebuild and an incremental patch per merge), the PR gate selects tests from it, and shadow validation replays a selective run against the full suite to measure recall before the selector could ever become the sole gate. Everything is wired as GitHub Actions workflows in `.github/workflows/`, with shared logic in `tools/test-graph/` and the plan/execute/report code in `tools/test-graph/src/main/java/org/dspace/testgraph/scheduler/`.

## Color legend

| Color | Class | Meaning |
|---|---|---|
| Blue | `gate` | PR gate (`test-affected.yml`): selection, legacy arms, plan execution |
| Green | `idx` | Index maintenance (`impact-index.yml`, `merge-patch.yml`) |
| Orange | `shadow` | Shadow validation / replay (`shadow-validation.yml`) |
| Gray | `artifact` | Inputs, triggers, artifacts, neutral start/end |
| Red | `fallback` | Failure or conservative fallback arm (full suite, abort, red job) |
| Purple | `guard` | Tooling guards (`gate-integrity.yml`, `tooling-checks.yml`) |
| Yellow | `decision` | A branch point (diamond) |

```mermaid
flowchart LR
  classDef gate fill:#dbeafe,stroke:#2563eb,color:#0f172a
  classDef idx fill:#dcfce7,stroke:#16a34a,color:#0f172a
  classDef shadow fill:#ffedd5,stroke:#ea580c,color:#0f172a
  classDef artifact fill:#f1f5f9,stroke:#475569,color:#0f172a
  classDef fallback fill:#fee2e2,stroke:#dc2626,color:#0f172a
  classDef guard fill:#f3e8ff,stroke:#9333ea,color:#0f172a
  classDef decision fill:#fef9c3,stroke:#ca8a04,color:#0f172a
  G["PR gate"]:::gate --- I["Index maintenance"]:::idx --- S["Shadow / replay"]:::shadow --- A["Inputs / artifacts"]:::artifact --- F["Failure / fallback"]:::fallback --- U["Tooling guards"]:::guard --- D["Decision point"]:::decision
```

## Flow A - PR gate (`test-affected.yml`)

Happy path is numbered 1-8. Fallback arms are red; the plan path is optional (flag-gated) and never replaces the legacy arms.

```mermaid
flowchart TD
  classDef gate fill:#dbeafe,stroke:#2563eb,color:#0f172a
  classDef decision fill:#fef9c3,stroke:#ca8a04,color:#0f172a
  classDef artifact fill:#f1f5f9,stroke:#475569,color:#0f172a
  classDef fallback fill:#fee2e2,stroke:#dc2626,color:#0f172a

  A["PR event"]:::artifact --> B["1. Checkout PR head<br/>fetch-depth 0"]:::gate
  B --> C["2. Resolve baseline<br/>newest impact-index run<br/>on PR base, else main"]:::gate
  C --> D{"baseline<br/>downloaded?"}:::decision
  D -- "no" --> F["FULL reactor<br/>UT + IT"]:::fallback
  D -- "yes" --> E{"built-from: single 40-hex<br/>and ancestor of HEAD?"}:::decision
  E -- "no: fail closed" --> F
  E -- "yes" --> G["3. Diff union<br/>built-from...HEAD<br/>+ PR base...HEAD"]:::gate
  G --> H["4. affected.sh<br/>classify changed files,<br/>query the index"]:::gate
  H --> P{"TEST_GRAPH_PLAN<br/>= true?"}:::decision
  P -- "no" --> I["5b. Legacy arms<br/>(authoritative run)"]
  P -- "yes" --> Q["5a. PlanCommand<br/>execution-plan.json"]:::artifact
  Q --> I
  I --> J{"baseline_found?"}:::decision
  J -- "false" --> F
  J -- "true" --> K{"BLAST_RE match?"}:::decision
  K -- "yes" --> F
  K -- "no" --> L{"force_full<br/>marker?"}:::decision
  L -- "yes" --> F
  L -- "no" --> M{"selection?"}:::decision
  M -- "UT + IT" --> N1["mvn -Dtest=UT<br/>-Dit.test=IT"]:::gate
  M -- "UT only" --> N2["mvn -Dtest=UT"]:::gate
  M -- "IT only" --> N3["mvn -Dit.test=IT"]:::gate
  M -- "none" --> O{"docs-only?"}:::decision
  O -- "yes" --> Z["exit 0<br/>green, zero tests"]:::artifact
  O -- "no" --> O2{"touched dspace*<br/>module?"}:::decision
  O2 -- "yes" --> N4["install reactor, then<br/>-pl modules UT + IT"]:::gate
  O2 -- "no" --> F
  N1 --> R["6. Backstops<br/>at least 1 report; every<br/>named class has a report"]:::gate
  N2 --> R
  N3 --> R
  N4 --> R
  F --> R
  R --> S{"plan flag on<br/>and legacy succeeded?"}:::decision
  S -- "yes" --> T["7. ExecuteCommand<br/>waves via WaveExecutor"]:::gate
  S -- "no" --> U["8. Upload affected-tests<br/>+ step summary"]:::artifact
  T --> V["Upload execution-results<br/>+ execution-metrics"]:::artifact
  V --> U
  T -.-> W["Red job<br/>exit 1: any identity not DONE<br/>exit 2: invalid plan"]:::fallback
```

## Flow B - Index maintenance

Left: the weekly full rebuild. Right: the per-merge incremental patch. Both publish the same `impact-index` artifact name, addressed by run id.

```mermaid
flowchart TD
  classDef idx fill:#dcfce7,stroke:#16a34a,color:#0f172a
  classDef decision fill:#fef9c3,stroke:#ca8a04,color:#0f172a
  classDef artifact fill:#f1f5f9,stroke:#475569,color:#0f172a
  classDef fallback fill:#fee2e2,stroke:#dc2626,color:#0f172a

  subgraph FULL["Impact Index - full rebuild (weekly safety net)"]
    direction TB
    F0["Trigger: weekly cron<br/>Mon 03:00 UTC or dispatch"]:::artifact
    F1["plan: matrix of<br/>module x shard"]:::idx
    F2["assemble: install reactor<br/>with test-class-graph, no tests"]:::idx
    F3["build cell: phase-module.sh<br/>shard tests -> per-test .exec<br/>-> static, reflection, config, build"]:::idx
    F4["Upload partial index<br/>idx-module-shard, 7 d"]:::artifact
    F5["merge: aggregate all partials"]:::idx
    F6["validate"]:::idx
    F7["built-from.txt = github.sha"]:::idx
    F8["Upload impact-index<br/>root-index.sqlite + built-from<br/>90 d"]:::artifact
    F0 --> F1 --> F2 --> F3 --> F4 --> F5 --> F6 --> F7 --> F8
  end

  subgraph PATCH["Merge Patch - incremental (every merge)"]
    direction TB
    P0["Trigger: push to main or<br/>task/test-class-graph-phase0,<br/>or dispatch"]:::artifact
    P1["Resolve newest baseline<br/>impact-index or merge-patch<br/>on this branch"]:::idx
    P2{"baseline usable?<br/>artifact, 40-hex built-from,<br/>different from HEAD"}:::decision
    P3["Stop: keep prior baseline<br/>(green, nothing published)"]:::artifact
    P4["affected.sh<br/>built-from...HEAD"]:::idx
    P5{"docs-only and<br/>nothing affected?"}:::decision
    P6["Run tests with coverage<br/>arms: blast, force_full,<br/>module fallback"]:::idx
    P7["phase-module.sh --skip-tests<br/>per-module delta partials"]:::idx
    P8["aggregate baseline + deltas<br/>prune on full reactor"]:::idx
    P9{"aggregate<br/>exit 3?"}:::decision
    P10["Keep prior baseline<br/>no publish"]:::fallback
    P11["validate, built-from = HEAD,<br/>upload impact-index"]:::idx
    P12{"tests failed?"}:::decision
    P13["Final gate: red job<br/>(after publication)"]:::fallback
    P0 --> P1 --> P2
    P2 -- "no" --> P3
    P2 -- "yes" --> P4 --> P5
    P5 -- "yes" --> P3
    P5 -- "no" --> P6 --> P7 --> P8 --> P9
    P9 -- "yes" --> P10
    P9 -- "no" --> P11
    P10 --> P12
    P11 --> P12
    P12 -- "yes" --> P13
  end
```

The index is fed by `dspace-test-trace`'s `PerTestCoverage` listener: after each test method it dumps the JaCoCo agent data to `target/per-test/<Class>.<method>__<N>.exec` (the `__N` suffix is stable across builds), and `phase-module.sh` turns those files plus the static graph into a partial SQLite index.

## Flow C - Shadow validation (`shadow-validation.yml`)

Artifact-only and fail-open: no branch of this flow can block a PR.

```mermaid
flowchart TD
  classDef shadow fill:#ffedd5,stroke:#ea580c,color:#0f172a
  classDef decision fill:#fef9c3,stroke:#ca8a04,color:#0f172a
  classDef artifact fill:#f1f5f9,stroke:#475569,color:#0f172a

  A["Test Affected completed<br/>(workflow_run) or shadow label"]:::artifact --> B["decide: count shadow<br/>reports this month"]:::shadow
  B --> C{"shadow label OR<br/>SHADOW_VALIDATION=true OR<br/>10% sample (PR number<br/>modulo 100 is 0-9)?"}:::decision
  C -- "no" --> C0["run=false<br/>shadow job skipped"]:::artifact
  C -- "yes" --> D{"cap 20/month reached<br/>and not labeled?"}:::decision
  D -- "yes" --> D0["Defer to next month<br/>run=false"]:::artifact
  D -- "no" --> E["run=true"]:::shadow
  E --> F["Checkout PR head"]:::shadow
  F --> G["Download latest Test Affected<br/>execution-results + execution-plan<br/>for the same head"]:::shadow
  G --> H{"execution-results<br/>available?"}:::decision
  H -- "no" --> H0["Not measured:<br/>warning, exit 1"]
  H -- "yes" --> I["Full reference suite<br/>mvn -fae install -P-assembly<br/>360 min timeout"]:::shadow
  I --> J["shadow-reference.py<br/>full-results.json +<br/>reference-status.json"]:::shadow
  J --> K["Rerun failures once<br/>for flaky evidence"]:::shadow
  K --> L{"reference<br/>complete?"}:::decision
  L -- "no" --> L0["No bound published<br/>(inconclusive)"]
  L -- "yes" --> M["ShadowReportCommand<br/>recall + Clopper-Pearson<br/>95% lower bound"]:::shadow
  M --> N["shadow-report.json<br/>+ shadow-summary.txt"]:::artifact
  L0 --> O["Upload shadow-validation-report<br/>always, 90 d"]:::artifact
  N --> O
  H0 --> O
  O --> P["Fail-open: every job is<br/>continue-on-error, never a gate"]:::shadow
```

## Flow D - Tooling guards

Brief: the two guards that protect the pipeline itself, plus the peripheral CI workflows.

```mermaid
flowchart LR
  classDef guard fill:#f3e8ff,stroke:#9333ea,color:#0f172a
  classDef decision fill:#fef9c3,stroke:#ca8a04,color:#0f172a
  classDef artifact fill:#f1f5f9,stroke:#475569,color:#0f172a
  classDef fallback fill:#fee2e2,stroke:#dc2626,color:#0f172a

  subgraph GI["gate-integrity: pull_request_target"]
    direction TB
    A["PR file list over the API<br/>opened, synchronize,<br/>reopened, edited"]:::artifact
    B{"file list complete?<br/>changed_files not above API<br/>entries, entries under 3000"}:::decision
    B -- "no" --> B0["Fail closed"]:::fallback
    B -- "yes" --> C{"path matches .github/, tools/,<br/>dspace-test-trace/ or pom.xml?<br/>(rename: both sides)"}:::decision
    C -- "yes" --> C0["Fail: PR edits the gate"]:::fallback
    C -- "no" --> C1["Pass"]:::guard
    A --> B
  end
  subgraph TC["tooling-checks: PR or push touching tools/** or workflows/**"]
    direction TB
    D1["Shell syntax"]:::guard --> D2["Workflow YAML parses"]:::guard
    D2 --> D3["Scheduler JUnit"]:::guard
    D3 --> D4["run-local-checks.sh"]:::guard
    D4 --> D5["run-merge-patch-checks.sh"]:::guard
  end
  subgraph PER["Peripheral"]
    direction TB
    P1["docker.yml<br/>image build + compose smoke"]:::artifact
    P2["codescan.yml<br/>CodeQL java + javascript"]:::artifact
  end
```

## Workflow by workflow

### Test Affected (PR gate) - `test-affected.yml`

- **When it runs:** on every `pull_request`, one job (`affected-tests`) on `ubuntu-latest`, timeout 360 minutes.
- **What it decides:** which tests to run from the baseline index, and whether the baseline is trustworthy (40-hex `built-from`, ancestor of HEAD); untrusted provenance, blast radius or `force_full` widen to the full suite. The legacy chain alone decides the run; the `TEST_GRAPH_PLAN` path is additive and executes the same selection a second time through `ExecuteCommand`.
- **What it produces:** `affected-tests` (14 d), `execution-plan` and `execution-results` (14 d, flag on), a step summary with the UT/IT CSVs.
- **What it does not do:** rebuild the index, attach the JaCoCo agent, or collect coverage.

### Impact Index (baseline) - `impact-index.yml`

- **When it runs:** weekly cron (Monday 03:00 UTC) and `workflow_dispatch`.
- **What it decides:** nothing per PR; it re-measures every module and shard to catch coverage drift, line shifts and new classes that patches could not track.
- **What it produces:** `impact-index` (90 d) = `root-index.sqlite` + `built-from.txt`, after `aggregate` and `validate`.
- **Shape:** `plan` (matrix) -> `assemble` (one full test install) -> `build` (one cell per module x shard) -> `merge` (union of partials).

### Merge Patch (baseline) - `merge-patch.yml`

- **When it runs:** push to `main` or `task/test-class-graph-phase0`, and `workflow_dispatch` with an optional `baseline_branch`; concurrency group `merge-patch`, no cancellation.
- **What it decides:** which tests the diff `built-from...HEAD` affects, then whether the baseline may advance: publication happens only if the index update (`aggregate`) succeeded; test failures are recorded and fail the job at the end, independently.
- **What it produces:** the updated `impact-index` (90 d), or nothing when the baseline is unusable, already current, or incompatible (aggregate exit 3 keeps the prior artifact).

### Shadow Validation (PR) - `shadow-validation.yml`

- **When it runs:** `workflow_run` when Test Affected completes (the replay then finds its artifacts), plus `pull_request` labeled for the manual `shadow` path; serialized by concurrency, only for the labeled, variable-forced or 10% sampled PRs, with a 20-runs/month cap counted from published shadow reports (the `shadow` label overrides the cap).
- **What it decides:** whether the selective artifact can be replayed at all, whether the full reference is complete enough to publish a recall bound, and whether any blocking false negative exists.
- **What it produces:** `shadow-validation-report` (90 d) with report, summary, full results, reference status, rerun results, Maven log and the selective plan/results; never a required check.

### Tooling guards

- **gate-integrity.yml:** on `pull_request_target` (opened, synchronize, reopened, edited), always from the base branch; reads the PR file list over the API and fails if the PR touches `.github/`, `tools/`, `dspace-test-trace/` or any `pom.xml`, or if the file list is incomplete (cap 3000).
- **tooling-checks.yml:** on PRs or pushes (main/task branch) touching `tools/**` or `.github/workflows/**`; shell syntax, workflow YAML parsing, the scheduler JUnit suite, `run-local-checks.sh` and `run-merge-patch-checks.sh`.
- **Peripheral:** `docker.yml` builds and smoke-tests DSpace images (only for `dspace/dspace`); `codescan.yml` runs CodeQL for Java and JavaScript. Neither participates in test selection.

## Step -> implementation concept

| Workflow | Step | Condition | Concept (what it decides) | Implemented by | Output | Failure mode |
|---|---|---|---|---|---|---|
| test-affected | Checkout PR head | `pull_request` | Full history so ancestry checks and union diffs work | `actions/checkout`, `fetch-depth: 0` | PR head worktree | Shallow history makes provenance unverifiable -> full suite |
| test-affected | Install JDK 21 | always | Toolchain | `actions/setup-java` | JDK 21 + Maven cache | Build fails |
| test-affected | Resolve baseline | always | Newest run that actually carries `impact-index`, across `impact-index.yml`/`merge-patch.yml` on PR base, then `main` | inline `gh run list` + artifacts probe | `db` path | No artifact -> `db` empty -> full suite; `gh` error -> step fails |
| test-affected | Validate provenance | baseline downloaded | Accept only a single 40-hex `built-from` that is an ancestor of HEAD | inline M6-PROV block | `db`, `diff_base` | Invalid -> `db` empty -> full suite |
| test-affected | Choose diff base | provenance valid | Diff from `built-from` only if it is also an ancestor of the PR base; otherwise keep the PR base and log | inline M6-PROV + `affected.sh` | union diff range | Diverged lineage -> warning, PR base only |
| test-affected | Fetch runtime deps | always | JaCoCo version from the reactor pom; tool jars | `pipeline-lib.sh` `jacoco_version`, `mvn dependency:get` | jars in `~/.m2` | Unresolvable version -> exit 1 |
| test-affected | Compute affected | always | Classify changed files and query the index over the union of both ranges | `affected.sh`; `TestGraph` `impacted`, `refine`, `reflection-resolve` | `ut.csv`, `it.csv`, FQCN sidecars, `force_full` | Lookup error or bad output line -> exit 1; index exit 3 -> `force_full` |
| test-affected | Generate plan | `TEST_GRAPH_PLAN=true` | Same selection as a validated JSON plan; index content hash as version | `PlanCommand`, `ExecutionPlanBuilder`, `PlanValidator` | `execution-plan.json` + artifact | Invalid plan -> step fails (no continue-on-error) |
| test-affected | Legacy arm: no baseline | `baseline_found=false` | Cannot know impact -> full reactor | `mvn install -P-assembly` | Surefire/Failsafe reports | Test failure -> red |
| test-affected | Legacy arm: blast radius | `BLAST_RE` match | Dependency/config/pipeline change invalidates the index | `pipeline-lib.sh` `BLAST_RE` | Full reactor | Test failure -> red |
| test-affected | Legacy arm: `force_full` | marker present | Reflection, SQL migration or unusable lookup -> fail closed | `affected.sh` marker | Full reactor | Test failure -> red |
| test-affected | Legacy arm: selection | UT and/or IT non-empty | Run exactly the selected classes | `mvn -Dtest=... -Dit.test=...` | Reports | Test failure -> red |
| test-affected | Legacy arm: empty | no selection | Docs-only -> exit 0; unclassified non-doc -> full; touched modules -> install then `-pl` suites | inline decision body | Reports or green exit | Zero tests allowed only for docs-only |
| test-affected | Zero-report backstop | any arm except docs-only | A selected run must have produced at least one report | `find */target/*-reports/TEST-*.xml` | pass/fail | No report -> exit 1 |
| test-affected | Per-class assertion | selection non-empty | Every named class produced a report; exact FQCN check when the sidecar exists, plus the simple-name floor | `fqcn_check` + simple-name loop | pass/fail | Missing report -> exit 1 |
| test-affected | Execute plan | flag on AND legacy success | Re-run the plan: waves -> module/type groups -> Maven; metrics universe from `cov_test` | `ExecuteCommand`, `WaveExecutor`, `MavenTestRunner`, `MetricsCollector` | `execution-results.json`, `execution-metrics.json` | Exit 1 any non-DONE; exit 2 invalid plan; skipped if legacy failed |
| test-affected | Uploads and summary | flag on / `always()` | Publish plan, results, metrics and the affected list | `actions/upload-artifact`, step summary | 4 artifacts, 14 d | `continue-on-error` |
| impact-index | Plan matrix | always | One cell per module x shard (api 6, webapp 8, oai 2, others 1) | inline `SHARDS` | matrix JSON | - |
| impact-index | Assemble | always | One full test install + listener + build cache for every shard | `mvn install -P-assembly -Ptest-class-graph -DskipTests` | Warmed `~/.m2`, test environment | Failure stops the shards |
| impact-index | Shard build | matrix cell | Run the shard's tests, then static/reflection/config and build the partial index | `phase-module.sh --shard N TOTAL --it` | `idx-module-shard.sqlite` (7 d) | Test failure recorded, not fatal; no `.exec` -> exit 1 |
| impact-index | Merge | all shards | Union partials, validate, stamp provenance | `run.sh aggregate`, `run.sh validate` | `impact-index` + `built-from.txt` (90 d) | No partials or invalid index -> fail |
| merge-patch | Resolve baseline | always | Newest artifact on this branch; refuse missing, malformed, or already-current provenance | inline `gh` | `db`, `base_sha` | Unusable -> stop green, prior baseline kept |
| merge-patch | Selection since baseline | baseline usable | `affected.sh` on `built-from...HEAD`; blast/`force_full`/module arms and `prune` derive from it | `affected.sh`, `pipeline-lib.sh` | UT/IT, `blast`, `modules`, `prune` | Lookup error -> exit 1 |
| merge-patch | Run with coverage | not skipped | Reactor-wide tests with per-test coverage; failures recorded, not fatal | `mvn -Ptest-class-graph` | Reports + `target/per-test` | S4 invalid run -> abort, nothing published |
| merge-patch | Build deltas | not skipped | Per-module partial from existing execs | `phase-module.sh --skip-tests` | `delta-*.sqlite` | No execs -> exit 1 |
| merge-patch | Aggregate | not skipped | Baseline + deltas (deltas only on a full reactor), prune stale keys | `run.sh aggregate` | `root-index.sqlite` | Exit 3 -> keep baseline, no publish; other -> red |
| merge-patch | Publish | `index_ok=true` | Validate, stamp HEAD, upload | `run.sh validate`, `actions/upload-artifact` | `impact-index` (90 d) | Not published otherwise |
| merge-patch | Final gate | `tests_ok=false` | Fail after publication, independently of the index outcome | inline `if:` | red job | Test failure |
| shadow-validation | Decide | Test Affected completed or label | Label OR variable OR 10% sample; 20/month cap unless labeled | inline SHADOW decision body | `run` output | Count failure -> 0 used |
| shadow-validation | Download selective | `run=true` | Test Affected artifacts from the completed run (PR context resolved from the payload/API) | `gh run download <run-id>` | plan + results | Missing -> not measured |
| shadow-validation | Full reference | selective available | Same full-reactor invocation as the gate, fail-at-end, 360 min | `mvn -fae install -P-assembly` | `maven-full.log`, exit code | Failure recorded, never blocking |
| shadow-validation | Record reference | selective available | Normalize reports and reactor status | `shadow-reference.py` | `full-results.json`, `reference-status.json` | Incomplete -> no bound |
| shadow-validation | Rerun failures | selective available | One rerun for flaky evidence | `shadow-reference.py` | `rerun-results.json` | - |
| shadow-validation | Report | reference complete | Selective vs full comparison, Clopper-Pearson bound, blocking false negatives | `ShadowReportCommand`, `ReplayHarness`, `RecallStatistics` | `shadow-report.json`, summary | Exit 1: incomplete reference or blocking FN (job is non-blocking) |
| shadow-validation | Upload | `always()` | Publish all evidence | `actions/upload-artifact` | report artifact (14 d) | Fail-open |
| gate-integrity | File list | `pull_request_target` | Complete list, 3000 cap, both sides of a rename | `gh api`, `jq` | pass/fail | Incomplete or protected path -> fail |
| tooling-checks | Guard suite | PR/push paths `tools/**` or workflows | Syntax, YAML, JUnit, harnesses | `mvn`, `bash` | pass/fail | Any check fails |
| docker | Image build | push/PR in `dspace/dspace` | Build/push images, compose smoke | `docker.yml` | images | Peripheral |
| codescan | CodeQL | push/PR `main`, weekly | Java + JavaScript analysis | `codescan.yml` | code-scanning alerts | Peripheral |

## How to read a run

1. **Selection:** open the "Compute affected tests" log and the `affected-tests` artifact: `ut.csv`, `it.csv`, `ut-fqcn.csv`, `it-fqcn.csv`, `force_full`.
2. **Plan:** when the flag is on, check the `execution-plan` artifact or the line `Execution plan written (module rows: ..., fallback ...)`; `fallbackReason` is `NONE`, `GRAPH_UNAVAILABLE` or `GLOBAL_CONFIG_CHANGED`.
3. **Results/metrics:** `execution-results` artifact holds `execution-results.json` (one row per identity) and `execution-metrics.json`; the universe there is `COUNT(DISTINCT name)` from `cov_test`, not the selection.
4. **Shadow:** `shadow-validation-report` holds `shadow-report.json`, `shadow-summary.txt`, `reference-status.json`; no bound is published when the reference is incomplete.
5. **A red run:** read the first failing step. A legacy-arm or `ExecuteCommand` failure is a real test failure; the S3/S4 backstop means the selection named classes that never ran (stale/renamed), not a failing test; merge-patch `aggregate` exit 3 keeps the baseline and publishes nothing; shadow validation never blocks a PR.

## Verification notes

- `TestGraph.java` was treated as a black box: only its command entry points were verified; `affected.sh` documents how `impacted`, `refine` and `reflection-resolve` are used.
- The scheduler classes were read at their public contracts (plan model, commands, `WaveExecutor`, `MavenTestRunner`, `MetricsReport`, `ReplayHarness`); private internals are not documented here.
- Mermaid rendering on GitHub was not executed locally; the diagrams use basic `flowchart` syntax with `classDef` and quoted labels only.
- Repository variables `TEST_GRAPH_PLAN` and `SHADOW_VALIDATION` are runtime state, not files: their defaults (`false`) come from the workflows.
