# Test-Graph — change-impact test index

A self-contained toolchain that builds a **test-impact index** for the DSpace
backend: a SQLite database mapping every source class, property, config file,
and Spring bean declaration to the tests that must be re-run when it changes.
A GitHub Actions pipeline publishes the index and consumes it in three
cadence layers:

* **Full rebuild** — `.github/workflows/impact-index.yml`, weekly + manual.
* **Merge patch** — `.github/workflows/merge-patch.yml`, every push to `main`.
* **PR gate** — `.github/workflows/test-affected.yml`, per PR: download the
  latest index and run **only** the tests affected by the PR.

Everything lives under `tools/test-graph/`: the single-file Java program
(`TestGraph.java`) plus small shell drivers, and a Maven module (`pom.xml`,
`src/main/java/org/dspace/testgraph/scheduler/`) for the scheduler/plan model.
`TestGraph.java` is not a Maven plugin: it is compiled and run directly
(`run.sh`) with three runtime jars resolved from your local `~/.m2`. The
scheduler module is built and tested separately with
`mvn -f tools/test-graph/pom.xml test`.

## How it works

```
            test execution                        aggregation
 ┌──────────────────────────┐              ┌────────────────────────┐
 │ JaCoCo agent (JMX)       │  per-test    │ TestGraph aggregate    │
 │   + PerTestCoverage      │  .exec files │   → root-index.sqlite   │
 │     (JUnit listener)     │ ───────────► │                        │
 └──────────────────────────┘              └────────────────────────┘
            │                                          │
            ▼                                          ▼
 ┌──────────────────────────┐              ┌────────────────────────┐
 │ TestGraph build          │              │ TestGraph impacted     │
 │   per-test .exec →       │              │   diff → affected     │
 │   cov_data (compact) +   │              │   test list (CI gate)  │
 │   class_refs/config_*    │              └────────────────────────┘
 └──────────────────────────┘
```

1. **Static graph** (`static`): scans compiled classes, records the
   class→class call/dependency edges (`edges.tsv`).
2. **Config refs** (`config`): scans source + Spring XML for property keys,
   config-file references, and bean declarations (`config_keys.tsv`,
   `bean_decls.tsv`, `property_refs.tsv`, `bean_refs.tsv`).
3. **Per-test coverage** (`build`): runs the module's tests under the
   `test-class-graph` Maven profile (attaches the JaCoCo agent + the
   `PerTestCoverage` JUnit listener). After *every* test the listener dumps
   that test's JaCoCo execution data to `target/per-test/<Class>.<method>.exec`.
   `build` reads those files, re-analyzes the compiled classes to get per-test
   **line** coverage for `org.dspace.*` classes (inner classes folded into
   their outer class; third-party classes are ignored), and stores it
   compactly: one deflated blob per class in `cov_data` (see *Index format*).
   The old `impact` (class→tests) and `test_covers` (test→classes) tables are
   no longer written — `impact` is derived at query time. `--classes` takes a
   path-separated list (default `<module>/target/classes`); the shard driver
   also passes `<module>/target/test-classes` so test-class coverage counts.
4. **Aggregate** (`aggregate`): unions the per-module (or per-shard) indexes
   into the repo-wide `root-index.sqlite`. `cov_test`/`cov_class` share a
   global namespace (tests/classes deduplicated by name and renumbered);
   `cov_data` is merged per class (each source blob decoded, line sets
   unioned, re-encoded, deflated). The static graph/config/bean tables are
   unioned/**deduplicated**, and `property_impact` is recomputed from the
   merged coverage.
5. **Impacted** (`impacted`): given a changed file / property / config /
   bean, returns the set of tests to run. The class→tests map is derived by a
   reverse BFS over `class_refs` from the changed class, then unioning the
   tests that cover each reached class (from `cov_data`). **Refine** (`refine`)
   narrows the candidates further to tests whose covered lines actually
   intersect the git diff — entirely in memory from `cov_data`, with no `.exec`
   files or compiled classes required.

## Prerequisites

* JDK 21 (same as the DSpace build).
* The runtime jars in your local Maven repo
  (`org.jacoco:org.jacoco.core`, `org.ow2.asm:asm`, `org.xerial:sqlite-jdbc`).
  `run.sh` resolves them from `~/.m2`; CI fetches them with `mvn dependency:get`.
* `dspace-test-trace` installed (`mvn install -f dspace-test-trace/pom.xml -DskipTests`).
  This is the out-of-reactor JUnit listener the `test-class-graph` profile adds
  as a test dependency.

## Commands

All commands run via `bash tools/test-graph/run.sh <cmd> [options]`.

| Command | Purpose | Key options |
| --- | --- | --- |
| `static`   | build class dependency graph | `--module <dir> [--out edges.tsv]` |
| `config`   | extract property/config/bean refs | `--module <dir> [--out dir] [--root <repo>]` |
| `build`    | per-test coverage → partial index | `--module <dir> [--module-name <name>] [--per-test dir] [--classes <dir>[:<dir>…]] [--db file]` |
| `refine`   | method-level refinement via git diff | `--db <file> (--diff <file\|-> \| --base <ref> [--head <ref>]) [--classes <dir>] [--with-module]` |
| `impacted` | query what tests a change hits | `--db <file> (--file \| --property \| --configfile \| --bean \| --beanfile) <value> [--with-module] [--csv]` |
| `aggregate`| merge partial indexes → root | `--out <file> --db <m1> [--db2 <m2> ...]` |
| `validate` | sanity-check an index | `--module <dir> [--per-test dir] [--db file]` |

`--module-name` pins the module identity recorded in `test_modules` (it
defaults to the module path relative to the repository root). `--with-module`
tags each selected test with its module, and `--csv` keeps the machine-readable
shape `PlanCommand` consumes:

```bash
bash tools/test-graph/run.sh impacted --db target/test-graph/root-index.sqlite \
  --file dspace-api/src/main/java/org/dspace/content/ItemServiceImpl.java \
  --with-module --csv > target/test-graph/selection.csv
java -cp tools/test-graph/target/classes org.dspace.testgraph.scheduler.PlanCommand \
  --selection-graph target/test-graph/selection.csv --repo-root . --out target/test-graph/plan/execution-plan.json
```

The plan consumer (`ExecuteCommand`) also accepts `--workers/--it-workers`
(pool dispatch with resource locks; unit capacity is `--workers` minus
`--it-workers`) and `--history/--retention` (a SQLite history store it ranks
by and updates).

`impacted` examples:

```bash
bash tools/test-graph/run.sh impacted --db target/test-graph/root-index.sqlite \
  --file dspace-api/src/main/java/org/dspace/content/ItemServiceImpl.java
bash tools/test-graph/run.sh impacted --db target/test-graph/root-index.sqlite \
  --configfile dspace/config/transforms/dspace-types.xml
bash tools/test-graph/run.sh impacted --db target/test-graph/root-index.sqlite \
  --property mail.server
```

## Index format (compact)

The index is deliberately small: the previous incarnation stored one row per
(class, test) pair plus a raw test→class table and grew to ~800 MB when merged;
the merged `root-index.sqlite` is now a few MB.

```sql
CREATE TABLE cov_test(id INTEGER PRIMARY KEY, name TEXT);
CREATE TABLE cov_class(id INTEGER PRIMARY KEY, name TEXT);
CREATE TABLE cov_data(class_id INTEGER PRIMARY KEY, blob BLOB);
```

Each `cov_data` blob holds one class's coverage as a deflated, delta-encoded
stream (line numbers are relative to the previous line, test ids relative to
the previous test, all `varint`-encoded):

    repeat { varint(testId - lastTestId);
             varint(nCoveredLines);
             nCoveredLines × varint(line - prevLine) }

Because every test boots the same DSpace kernel, consecutive tests cover
near-identical line sets, so the deltas collapse and deflate compresses them
~100×. Queries only decompress the blobs of the classes in a change's closure.

Other tables (unchanged from the static/config phases): `class_refs(from_c,
to_c, kind)`, `property_refs`, `bean_refs`, `config_keys`, `bean_decls`,
`property_impact(key, test)`, `config_consumers`. Format v1 optionally adds
`test_modules(test, module)` (test class → owning Maven module): it is
additive, old readers ignore it and new readers degrade when it is absent, so
`PRAGMA user_version` stays 1 and the strict exit-code-3 contract is unchanged.
It is part of `content_hash`.

`impact` (class→tests) is **not stored** — it is derived at query time by a
reverse closure over `class_refs` (step 5 above). Dropping it is the main size
win: in the old format `impact` alone was ~400 MB, of which ~77% were rows for
third-party classes (`org.h2.*`, `org.jaxen.*`, …) that can never change and so
never need re-testing.

## Local: per-module workflow

```bash
cd dspace-tcg-phase0
bash tools/test-graph/run.sh static  --module dspace-api
bash tools/test-graph/run.sh config  --module dspace-api --root .
bash tools/test-graph/run.sh build   --module dspace-api --per-test dspace-api/target/per-test \
  --classes dspace-api/target/classes:dspace-api/target/test-classes
bash tools/test-graph/run.sh validate --module dspace-api --per-test dspace-api/target/per-test
```

## Repo-wide (sequential): `phase-all.sh`

`phase-all.sh [--it] [--root .] [--out <file>]` runs every module's
static → config → build, then aggregates into `root-index.sqlite`. Used for a
local full rebuild.

## Parallel pipeline (CI)

To cut wall-clock, the index is built by sharding tests across a CI matrix:
each cell runs **one module + one shard** (a subset of that module's test
classes) and produces a *partial* index from only that shard's coverage. A
final `merge` job downloads every partial and unions them with `aggregate`.

Two drivers support this:

* **`split-tests.sh --module <dir> --total <N>`** enumerates the module's test
  classes (FQCNs), classifies them as unit (`*Test`/`Test*`/`*Tests`/`*TestCase`)
  vs integration (`IT*`/`*IT`/`*ITCase`), skips inner and `Abstract*` classes,
  and writes round-robin shard lists
  `<module>/target/test-graph/shard-<i>-ut.txt` / `shard-<i>-it.txt`.
* **`phase-module.sh <module> --shard <N> <TOTAL> [--it] [--root .] [--db-out <file>]`**
  runs only that shard's tests (via `-Dtest=@shard-ut.txt` / `-Dit.test=@shard-it.txt`),
  then builds the partial index from the shard's `target/per-test` directory,
  passing `--classes <module>/target/classes:<module>/target/test-classes`.

### `.github/workflows/impact-index.yml`

A **full rebuild** of the baseline, run on a schedule (weekly, Monday 03:00 UTC)
or manually via `workflow_dispatch`. The PR gate (`test-affected.yml`) and the
merge patch (`merge-patch.yml`) both read its `impact-index` artifact.

Four jobs:

1. **`plan`** — emits the build matrix (one cell per `module × shard`) from a
   shard-count map.
2. **`assemble`** — installs all modules + the server-webapp test environment +
   `dspace-test-trace` into the Maven repo (populates `cache: maven`) **once**.
3. **`build`** — the matrix; each cell runs `phase-module.sh` and uploads a
   `idx-<module>-<shard>` artifact. `fail-fast: false`; a shard's test failure
   does not fail the job (the partial index is still produced — the PR gate runs
   the real affected tests and would surface failures). Runs with `mvn -o -B`
   (offline) since `assemble` warmed the cache, and fetches the tool jars only
   when missing.
4. **`merge`** — downloads all `idx-*` artifacts, runs `aggregate` into
   `root-index.sqlite`, validates, and publishes the `impact-index` artifact
   (90-day retention, with `built-from.txt` recording the source commit).

### Cadence (three layers)

1. **PR gate** (`test-affected.yml`, per PR) — runs only the tests affected by
   the PR diff, from the latest published baseline.
2. **Merge patch** (`merge-patch.yml`, every push to `main`) — a cheap
   incremental update that re-runs only the tests affected by the pushed
   commits and merges their fresh coverage into the existing baseline. See below.
3. **Full rebuild** (`impact-index.yml`, weekly + manual) — the safety net. It
   re-runs everything so line-tables and coverage that the patches could not
   track (drift induced by refactors, new/changed tests over time, build
   non-determinism) are re-observed end to end.

### `.github/workflows/merge-patch.yml` (incremental baseline)

The full rebuild is expensive (~2 runner-hours). To keep the baseline current
between weekly rebuilds, every merge to `main` patches it instead of rebuilding:

1. Download the latest successful `impact-index` artifact (from the weekly full
   rebuild *or* a previous merge patch) and read the `built-from.txt` commit it
   was computed from.
2. Run `affected.sh --db baseline --base <built-from> --head <HEAD>` to select
   the tests affected by the pushed commits.
3. Run **only** those tests (UT via `-Dtest=`, IT via `-Dit.test=`, per-module)
   under the `test-class-graph` profile, so fresh per-test `.exec` files land in
   each module's `target/per-test`.
4. For each module, build a **delta partial** from its freshly-run execs:
   `phase-module.sh <module> --skip-tests --db-out deltas/delta-<module>.sqlite`
   (`--skip-tests` skips the test-run phase and just runs the index build over
   the existing `target/per-test` dir).
5. `aggregate --db <baseline> --db2 <delta>...` unions the deltas into the
   baseline — conservative, never drops coverage — and publishes the patched
   `root-index.sqlite` as a new `impact-index` artifact with an updated
   `built-from.txt`.

If `built-from.txt` is missing/equal to the pushed SHA, or no tests are
affected, the workflow exits early keeping the prior baseline. A failing
affected test does not abort the patch: the job logs a `!!` warning and still
merges whatever coverage was captured (the failing test is reported out of
band for `main`).

`phase-module.sh` also accepts `--tests U I` to run an explicit comma-separated
list of unit (U) / integration (I) test classes (used by manual incremental
runs) — it bypasses `split-tests` sharding.

### Tuning shard counts

Edit the `SHARDS` array in the `plan` job. Higher numbers spread a module's
tests across more workers (lower per-job time, more jobs). Current defaults
(webapp runs `--it` and boots many Spring contexts, so it is ~3x slower per
test and gets more workers):

| Module | Shards |
| --- | --- |
| dspace-api | 6 |
| dspace-server-webapp | 8 |
| dspace-oai | 2 |
| dspace-services | 1 |
| dspace-rdf | 1 |
| dspace-sword | 1 |
| dspace-swordv2 | 1 |
| dspace-iiif | 1 |
| dspace-saml2 | 1 |

### Correctness note

Each shard observes a **disjoint** set of tests, so `cov_test`/`cov_class`/
`cov_data` merge exactly (tests/classes deduplicated globally, coverage blobs
unioned per class). The module-level `config_*`/`bean_*` rows are identical
across that module's shards and are collapsed by the dedup step in `aggregate`.
The merged `root-index.sqlite` is therefore content-equivalent to a single
sequential build.

### Shipping partials

`build` reuses the previous run's database file, so dropping the old tables
leaves free pages and the partial file can stay large (most of its size is
empty pages). `aggregate` writes a fresh file and is naturally small. To ship
individual partial artifacts compactly, run a `VACUUM` on them first
(`sqlite3 <file> 'VACUUM'`).

## CI: PR gate (`test-affected.yml`)

Downloads the latest `impact-index` artifact, computes the affected test set
from the PR diff via `affected.sh`, and runs only those tests (UT via
`-Dtest=`, IT via `-Dit.test=`), falling back to the full module suites when a
diff is too large or no index is available.

`TEST_GRAPH_PLAN` (job env, default `'false'`) additionally builds an
`ExecutionPlan` JSON from the same selection with `PlanCommand` and uploads it
as the `execution-plan` artifact. The two plan steps are `continue-on-error`
and shadow-only: the legacy arms still decide which tests run, and setting the
flag back to `'false'` (or deleting the steps) rolls the feature back.

Because the compact index stores line-level coverage (`cov_data`), `refine`
can narrow the affected set without `target/per-test` `.exec` files or compiled
classes. `affected.sh` always routes non-Spring XML config changes through the
index-only `refine --configfile`; when the index has no coverage it degrades to
the class-level `impacted --configfile` set, so it never returns fewer tests.

## Troubleshooting

* **Partial index has 0 rows** — the module's tests did not run under the
  `test-class-graph` profile (JaCoCo agent missing, or no exec files in
  `target/per-test`). Check that `dspace-test-trace` is installed and the
  profile is active.
* **`aggregate` reports duplicate-looking rows** — expected only if the same
  partial is passed twice by mistake; the dedup step collapses legitimately
  repeated module-level config rows.
* **A shard job failed but the merge succeeded** — by design: `phase-module.sh`
  continues past test failures (`|| echo`) so the partial index is still
  produced. Inspect the shard's logs for the actual test failure.
