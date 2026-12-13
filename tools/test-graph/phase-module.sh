#!/usr/bin/env bash
# phase-module.sh - build a PARTIAL test-impact index for one module + one
# shard, for later merging with `aggregate`.
#
# Unlike phase-all.sh (which runs a module's full suite sequentially), this
# script scopes the tests to a single shard (a subset of test classes) so the
# work can be spread across parallel CI workers. Each invocation produces one
# partial `impact-index.sqlite` containing only the coverage observed while
# running that shard's tests; `aggregate` unions all partials into the
# repository-wide index.
#
# Usage:
#   phase-module.sh <module> [--shard <N> <TOTAL>] [--tests <ut-csv> <it-csv>] [--it] [--root <dir>] [--db-out <file>]
#
#   <module>      Maven module directory (e.g. dspace-api)
#   --shard N TOTAL   Run only shard N (1-based) of TOTAL, via split-tests.sh
#   --tests U I       Run an explicit affected-test subset (comma-separated simple
#                     class names; merge-patch mode — bypasses split-tests)
#   --skip-tests      Skip the test-run phase entirely (delta partial build:
#                     static + config + index from existing target/per-test execs)
#   --it           Also run integration tests (Failsafe) for the shard/subset
#   --root <dir>   Repo root, passed to the `config` step (for cross-module refs)
#   --db-out <file>   Where to write the partial index (default module/target/...)
#
# Environment:
#   SOURCE_COMMIT   Commit the index is built from, recorded as meta.source_commit
#                   in the partial index (default: "unknown"). CI exports the
#                   checked-out github.sha so a merged index carries real
#                   provenance instead of "unknown".
#   MVN             Maven command, may carry flags (default: mvn)
#
# Phase order is deliberate: the test run happens FIRST (it compiles
# target/classes + target/test-classes), then `static` extracts the class graph
# from those compiled classes, then `config`, then `build`. On fresh CI runners
# there are no compiled classes until mvn runs. Any failure aborts the script
# (set -euo pipefail): a broken shard must fail loudly, not ship an empty index.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$REPO"

MODULE="${1:?phase-module.sh: module required}"
shift
SHARD=""
TOTAL=""
RUN_IT=0
ROOT_ARG=""
DB_OUT=""
UT_LIST=""
IT_LIST=""
SKIP_TESTS=0
MVN="${MVN:-mvn}"
# MVN may carry flags (e.g. "mvn -o -B") from CI job env; split on whitespace
# so "$MVN" quoting is never an issue (a quoted multi-word string would be
# treated as a single command name).
read -r -a MVN_ARR <<< "$MVN"

TEST_FAIL=0
# Run tests but NEVER abort the shard on failure: a teardown flake or real test
# failure still produced per-test .exec coverage; the PR gate re-runs the
# affected tests and surfaces failures. This matches the documented contract
# ("a shard's test failure does not fail the job").
mvn_tests() {
  "${MVN_ARR[@]}" "$@" || {
    TEST_FAIL=1
    echo "phase-module: TESTS FAILED (exit $?) - recording, continuing to build partial index" >&2
  }
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --shard)  SHARD="$2"; TOTAL="$3"; shift 3 ;;
    --tests)  UT_LIST="$2"; IT_LIST="$3"; shift 3 ;;
    --skip-tests) SKIP_TESTS=1; shift ;;
    --it)     RUN_IT=1; shift ;;
    --root)   ROOT_ARG="--root $2"; shift 2 ;;
    --db-out) DB_OUT="$2"; shift 2 ;;
    *) echo "phase-module.sh: unknown option: $1" >&2; exit 2 ;;
  esac
done

TG="$REPO/tools/test-graph/run.sh"
PER_TEST="$REPO/$MODULE/target/per-test"

# 1) Run this shard's/subset's tests with the test-class-graph profile (JaCoCo
#    agent + PerTestCoverage listener). Start from a clean per-test dir so the
#    produced .exec files belong to THIS invocation only (critical for correct
#    partial index). --skip-tests (merge-patch delta build) preserves the .exec
#    files and the compiled classes written by an earlier step.
if [[ "$SKIP_TESTS" -eq 0 ]]; then
  rm -rf "$PER_TEST"
fi

if [[ "$SKIP_TESTS" -eq 1 ]]; then
  : # per-test execs already present; build the delta partial below
elif [[ -n "$UT_LIST" || -n "$IT_LIST" ]]; then
  # Explicit affected-test subset (merge-patch mode): run ONLY these tests and
  # let `build` produce a delta partial whose coverage is absent for everything
  # else. Aggregating it into the existing baseline refreshes just those classes.
  if [[ -n "$UT_LIST" ]]; then
    mvn_tests -pl "$MODULE" -Ptest-class-graph -DskipUnitTests=false -DskipIntegrationTests=true \
      test "-Dtest=$UT_LIST"
  fi
  if [[ "$RUN_IT" -eq 1 && -n "$IT_LIST" ]]; then
    mvn_tests -pl "$MODULE" -Ptest-class-graph -DskipUnitTests=true -DskipIntegrationTests=false \
      verify "-Dit.test=$IT_LIST"
  fi
elif [[ -n "$SHARD" && -n "$TOTAL" ]]; then
  bash "$REPO/tools/test-graph/split-tests.sh" --module "$MODULE" --total "$TOTAL"
  UT_REL="target/test-graph/shard-$((SHARD-1))-ut.txt"
  IT_REL="target/test-graph/shard-$((SHARD-1))-it.txt"
  if [[ -s "$MODULE/$UT_REL" ]]; then
    UT_LIST="$(paste -sd, "$MODULE/$UT_REL")"
    mvn_tests -pl "$MODULE" -Ptest-class-graph -DskipUnitTests=false -DskipIntegrationTests=true \
      test "-Dtest=$UT_LIST"
  fi
  if [[ "$RUN_IT" -eq 1 && -s "$MODULE/$IT_REL" ]]; then
    IT_LIST="$(paste -sd, "$MODULE/$IT_REL")"
    mvn_tests -pl "$MODULE" -Ptest-class-graph -DskipUnitTests=true -DskipIntegrationTests=false \
      verify "-Dit.test=$IT_LIST"
  fi
  if [[ ! -s "$MODULE/$UT_REL" && ! -s "$MODULE/$IT_REL" ]]; then
    # This module has no test classes (or none on this shard): nothing to
    # run. Compile the classes so `static` can still extract the module's
    # node + edges; the partial will be config/static-only (no coverage),
    # which is correct. Without this a test-less module tripped the
    # "no .exec files produced" guard below.
    echo "phase-module: $MODULE has no tests - compiling classes for the static graph"
    "${MVN_ARR[@]}" -pl "$MODULE" -DskipUnitTests=true -DskipIntegrationTests=true test-compile
    NO_TESTS=1
  fi
else
  if [[ "$RUN_IT" -eq 1 ]]; then
    mvn_tests -pl "$MODULE" -Ptest-class-graph -DskipUnitTests=false -DskipIntegrationTests=false \
      verify
  else
    mvn_tests -pl "$MODULE" -Ptest-class-graph -DskipUnitTests=false -DskipIntegrationTests=true \
      test
  fi
fi

# 2) Fail fast if the invocation should have produced per-test .exec files but
#    produced none: an empty partial would silently dilute the aggregated
#    baseline, and a --skip-tests delta would be a no-op identity aggregate that
#    still advances built-from.txt (the original false-green). Skipped only for
#    test-less modules (NO_TESTS=1).
if [[ "${NO_TESTS:-0}" -eq 0 ]]; then
  n_exec=0
  if [[ -d "$PER_TEST" ]]; then
    n_exec="$(find "$PER_TEST" -maxdepth 1 -name '*.exec' | wc -l | tr -d ' ')"
  fi
  if [[ "$n_exec" -eq 0 ]]; then
    if [[ "$SKIP_TESTS" -eq 1 ]]; then
      echo "phase-module: ERROR: --skip-tests delta build found no .exec files under $PER_TEST" >&2
    else
      echo "phase-module: ERROR: no per-test .exec files produced under $PER_TEST (mvn test/verify failed?)" >&2
    fi
    exit 1
  fi
fi

# 3) Static class graph + config/property/bean refs (module-wide; identical for
#    every shard of this module, so the merged graph is unaffected by sharding).
#    Runs AFTER the tests so the compiled classes exist (static reads .class
#    files from target/classes + target/test-classes; config reads resources).
"$TG" static  --module "$MODULE"
if [[ ! -s "$MODULE/target/test-graph/edges.tsv" ]]; then
  echo "phase-module: ERROR: static produced an empty edges.tsv for $MODULE (no compiled classes?)" >&2
  exit 1
fi
# Reflection sites (ASM phase 0): read from the compiled classes so `build` can
# populate the index's reflection_sites table. An index WITHOUT that table makes
# `reflection-check` exit 3 (fail closed -> full reactor), so this must run for
# both the full baseline and every merge-patch delta. An empty result is fine.
"$TG" reflection --module "$MODULE"
"$TG" config  --module "$MODULE" $ROOT_ARG

# 4) Build the partial index from only this invocation's per-test .exec files.
DB="${DB_OUT:-$REPO/$MODULE/target/test-graph/impact-index.sqlite}"
"$TG" build --module "$MODULE" --per-test "$PER_TEST" \
    --classes "$REPO/$MODULE/target/classes:$REPO/$MODULE/target/test-classes" --db "$DB" \
    --source-commit "${SOURCE_COMMIT:-unknown}"
echo "phase-module: wrote $DB"

if [[ "$TEST_FAIL" -eq 1 ]]; then
  echo "phase-module: partial index built despite test failures in $MODULE (shard ${SHARD:-all}/${TOTAL:-all}) - failures must be surfaced by the PR gate" >&2
fi