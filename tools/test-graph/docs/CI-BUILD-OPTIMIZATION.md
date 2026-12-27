# CI build-time optimization (whole build, not only test execution)

## Handoff baseline evaluation

Measured on the fork (`vins01-4science/DSpace`) and documented in
`HANDOFF-EVAL-INCREMENTAL-GAIN.md`:

| Workflow | Handoff time | What dominates |
|---|---:|---|
| Test Affected | 4m31s | ~3m50s full Maven reactor install/assembly; 1 affected test itself ~3s |
| Impact Index | 15m49s | assemble install + 21 parallel test shards + cache uploads |
| Shadow validation | 36m15s | full reference suite (ground truth) + selective rerun |
| Merge Patch | 64m02s | full reactor install, UT and IT reactor passes, test suite, delta partials |
| Fallback/full suite | 41m50s | full reactor test run |

The often-quoted 9.4× ratio (4m31s vs 41m50s) is from a probe with one
affected test versus a failed full run; it is **not** a general speedup and
the handoff correctly flags unmeasured fallback rate and recall coverage.
The real opportunity is the **fixed build floor** repeated in every workflow:
Maven reactor startup, compilation/packaging/assembly, dependency resolution,
test-phase reactor passes, cache churn, and serial post-test partial builds.

## Applied changes

1. **Apache Maven Daemon (mvnd 1.1.0), pinned and checksum-verified**
   (`tools/ci/install-mvnd.sh`)
   - Transparent `mvn` wrapper on `PATH`: all existing workflow commands and
     static harness assertions remain unchanged.
   - Compile/package/install phases that skip tests use `-T 2` (parallel
     independent reactor modules). Any command that can run tests (`test`,
     `verify`, `-DskipUnitTests=false`, `-DskipIntegrationTests=false`,
     `-DskipTests=false`) is forced to `-T 1` to preserve DSpace test isolation.
   - Explicit `-T/--threads` from callers wins; `-Dmvnd.maxHeapSize` is passed
     to the daemon rather than relying on client-only `MAVEN_OPTS`.
   - Download/checksum failure warns and exits 0, leaving stock Maven working.

2. **Maven build-cache extension 1.2.3 for compile/package restores only**
   (`tools/ci/enable-build-cache.sh`, CI-only `.mvn/extensions.xml`,
   `.mvn/maven.config`, generated config)
   - `maven-surefire-plugin` and `maven-failsafe-plugin` are in
     `executionControl/runAlways`: test execution and per-test `.exec`
     coverage are never cached.
   - Properties are written to `.mvn/maven.config` because mvnd's daemon does
     not inherit client-JVM system properties from `MAVEN_OPTS`.
   - Enabled in `test-affected.yml`, `build.yml`, `shadow-validation.yml`
     (restore-only) and `impact-index.yml` (only the weekly assemble job saves).
   - `impact-index.yml` assembles **both** profile and non-profile outputs into
     the same content-addressed cache: `test-class-graph` changes the effective
     POM/cache key, so the extra skip-test warm-up makes restore hits real for
     `test-affected.yml` / `build.yml` / `shadow-validation.yml`, while shards
     keep hitting the profile build.
   - Fixed the handoff cache-key problem: static keys never refreshed across
     commits. Assemble now saves under a run-scoped key
     (`...-assemble-${{ github.run_id }}`); all 21 shards and PR/weekly
     consumers use `actions/cache/restore` with the prefix, eliminating 21
     competing saves and stale-cache reuse.

3. **Merge Patch pipeline (`merge-patch.yml`)**
   - Full install of listener + test reactor moved **after** baseline lookup
     and affected-set computation, gated on having a baseline and a non-skip
     affected set. Docs-only, cold-start and already-current pushes no longer
     pay for a full reactor install.
   - UT + IT selection now runs in **one** `verify` reactor pass when both are
     non-empty (same selection flags, one surefire/failsafe lifecycle); UT-only
     and IT-only retain their specialized commands.
   - Per-module delta partials run with bounded parallelism
     (`xargs -P ${DELTA_JOBS:-4}`), since each writes an independent sqlite file.
   - Build cache intentionally remains disabled here, respecting the handoff's
     documented SNAPSHOT/DSpace-home corruption failure mode.

4. **All heavy workflows use mvnd**
   `test-affected.yml`, `merge-patch.yml`, `impact-index.yml`, `build.yml`,
   `shadow-validation.yml`.

## Expected impact

These are engineering estimates from the handoff time split, not CI rerun
measurements (no workflow_dispatch benchmark was run here):

- **Test Affected**: the dominant loop is the full reactor install. With a
  warm main-branch content-addressed cache plus mvnd `-T 2`, compilation and
  packaging for unchanged modules should be restored instead of rebuilt, with
  the unchanged ~3s test execution left intact. Expected meaningful reduction
  from the 4m31s baseline toward the setup/harness floor (roughly 1–2 minutes
  on cache hit; smaller gain on complete cache miss). The job's actual benefit
  depends on cache hit rate across commits.
- **Merge Patch**: docs-only/cold/skip cases avoid Maven entirely after
  baseline resolution; UT+IT combine removes a second reactor start; parallel
  deltas overlap the post-test static/index work; mvnd reduces repeated JVM
  warm-up. Largest absolute savings on the 64m02s path, dominated by actual
  test runtime which cannot be cached.
- **Impact Index**: shards now restore a fresh weekly cache instead of stale
  per-module keys, uploads are removed from shards, assemble uses parallel
  build; one extra non-profile weekly warm-up is a deliberate weekly trade for
  PR/weekly consumers. Net effect should reduce cache churn and shard compile
  time; exact assemble time depends on how much the two profile builds share.
- **Build / Shadow validation**: tests still run in full (by design), but
  compile/package preparation is reused or parallelized, plus mvnd startup
  savings. The 36m15s reference validation remains a test-time floor unless
  the suite itself is sharded or made faster.

## Validation performed

- `bash -n` on both CI scripts.
- All workflow YAML parses.
- Local harnesses: `run-local-checks.sh` (passed with skips),
  `run-merge-patch-checks.sh` (all passed), `run-plan-ci-checks.sh`
  (51 passed), `run-index-checks.sh` (167 passed),
  `run-shadow-workflow-checks.sh` (passed).
- End-to-end local smoke test of mvnd 1.1.0 install (checksum verified),
  transparent wrapper, `.mvn/maven.config` cache properties, build-cache
  extension load with mvnd, and a second build restored from cache.

## Remaining opportunities (not applied)

- Test suite sharding/rebalancing (including coverage merge) for the weekly
  build and shadow reference; highest remaining wall-clock lever but requires
  preserving aggregate JaCoCo/report semantics.
- Storing a ready-to-use Maven local repository or compiled artifacts for the
  exact PR head (not just unchanged modules) on main; content-addressed cache
  already handles unchanged modules.
- Measuring real PR hit rates and fallback frequencies from CI run artifacts
  before tightening the handoff's selective-execution claims.
