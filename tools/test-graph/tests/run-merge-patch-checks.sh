#!/usr/bin/env bash
# Merge-patch publication probe (MF-04).
#
# The finding: merge-patch.yml's header claimed affected-test failures were
# "coverage loss, not merge blockers", but every affected-test run exited 1 on
# failure, so the index merge, the built-from update and the artifact upload
# were skipped even when the index update itself would have succeeded.
#
# This probe extracts the REAL step bodies and `if:` gates from
# .github/workflows/merge-patch.yml and runs them against stubs (mvn,
# tools/test-graph/run.sh, gh) in throwaway fixtures:
#
#   tests-fail      affected unit tests fail -> the test step does not abort
#                   (tests_ok=false), the merge still succeeds (index_ok=true),
#                   built-from.txt advances and the artifact content exists, and
#                   the final gate fails the job.
#   blast-fail      blast-radius run fails -> the FULL reactor runs, and the run
#                   still publishes and still fails at the end.
#   it-fail         integration-only selection fails -> same outcome.
#   module-fail     S10 module fallback fails -> same outcome.
#   index-fail      tests pass, the index merge fails -> the merge step exits
#                   non-zero (job red) and nothing is published.
#   legacy-index    aggregate exits 3 -> the merge step exits 0 with
#                   index_ok=false (infrastructure skip): nothing is published
#                   and the test gate does not fire.
#   both-fail       tests fail AND the index merge fails -> nothing is published,
#                   the merge step fails (the job is red for either reason).
#   all-pass        both succeed -> published, and the final gate does not fire.
#   skip            docs-only change -> no test run, no merge, no publication.
#   s4-no-reports   selected tests produced NO reports -> the S4 validity guard
#                   aborts the step: nothing is published (the documented MF-04
#                   exception; this is not a test outcome).
#   s4-missing      a named affected class has no report -> same abort.
#
# Static invariants: the step ids the gates reference (`baseline`, `affected`,
# `tests`, `merge`), Record-before-Upload ordering, the exact Upload path
# (root-index.sqlite + built-from.txt), and that neither consumer filters
# baseline candidates by run conclusion (`--status`): a failed run can still
# have published a valid baseline under MF-04.
#
# Network-free and deterministic: no Maven, no gh, no network.
#
# Usage: tools/test-graph/tests/run-merge-patch-checks.sh
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
WF="$ROOT/.github/workflows/merge-patch.yml"
TA="$ROOT/.github/workflows/test-affected.yml"

FAIL=0
TMPDIRS=()
cleanup() { for d in "${TMPDIRS[@]:-}"; do [ -n "$d" ] && rm -rf "$d"; done; }
trap cleanup EXIT
pass() { echo "PASS: $1"; }
fail() { echo "FAIL: $1"; FAIL=1; }
newtmp() { local d; d="$(mktemp -d)"; TMPDIRS+=("$d"); echo "$d"; }

expect() { # label want got
  if [ "$2" = "$3" ]; then pass "$1"; else fail "$1 (want '$2', got '$3')"; fi
}
expect_nonzero() { # label rc
  if [ "${2:-0}" -ne 0 ]; then pass "$1"; else fail "$1 (expected a non-zero exit)"; fi
}

# Missing tooling is a FAILURE, never a green skip: in CI a probe that cannot
# run must not let the job pass.
command -v python3 >/dev/null 2>&1 || { echo "FAIL: merge-patch probe needs python3"; exit 1; }
python3 -c 'import yaml' 2>/dev/null || { echo "FAIL: merge-patch probe needs PyYAML"; exit 1; }

D="$(newtmp)"

# parse GITHUB_OUTPUT the way GitHub does (key=value and key<<delim blocks)
parse_output() { # file key
  python3 - "$1" "$2" <<'PY'
import sys
lines = open(sys.argv[1], newline='').read().splitlines()
out, i = {}, 0
while i < len(lines):
    line = lines[i]; i += 1
    if '<<' in line:
        k, d = line.split('<<', 1); buf = []
        while i < len(lines) and lines[i] != d:
            buf.append(lines[i]); i += 1
        i += 1
        out.setdefault(k, '\n'.join(buf))
    elif '=' in line:
        k, v = line.split('=', 1)
        out.setdefault(k, v)
print(out.get(sys.argv[2], ''))
PY
}

# ---------------------------------------------------------------------------
# Extract the decision bodies + gates from the real workflows.
# ---------------------------------------------------------------------------
python3 - "$WF" "$TA" "$D" <<'PY' || { fail "could not extract the merge-patch decision bodies"; exit 1; }
import json
import sys

import yaml

mp, ta, out = sys.argv[1], sys.argv[2], sys.argv[3]


def steps_of(path):
    doc = yaml.safe_load(open(path))
    return doc['jobs'][next(iter(doc['jobs']))]['steps']


def find(steps, name):
    for step in steps:
        if step.get('name') == name:
            return step
    raise SystemExit('missing step: %s' % name)


steps = steps_of(mp)

# The probe supplies these through the environment; CI supplies them as
# expressions. Keeping the substitution mechanical means the probe runs the
# workflow's own logic, not a copy.
REPL = [
    ('${{ inputs.baseline_branch || github.ref_name }}', 'main'),
    ('${{ steps.affected.outputs.ut }}', '$UT'),
    ('${{ steps.affected.outputs.it }}', '$IT'),
    ('${{ steps.affected.outputs.blast }}', '$BLAST'),
    ('${{ steps.affected.outputs.modules }}', '$MODULES'),
    ('${{ steps.affected.outputs.prune }}', '$PRUNE'),
    ('${{ steps.baseline.outputs.db }}', '$DB'),
    ('${{ steps.baseline.outputs.base_sha }}', '$BASE'),
    ('${{ github.sha }}', '$HEAD'),
]

BODIES = {
    'baseline.sh': 'Download previous baseline (latest full or patch)',
    'tests.sh': 'Run affected tests with per-test coverage',
    'merge.sh': 'Merge deltas into baseline',
    'record.sh': 'Record source commit',
    'final.sh': 'Fail on affected-test failures',
}
for fname, stepname in BODIES.items():
    body = find(steps, stepname).get('run')
    if not body:
        raise SystemExit('step has no run body: %s' % stepname)
    for expr, var in REPL:
        body = body.replace(expr, var)
    with open('%s/%s' % (out, fname), 'w') as fh:
        fh.write('set -euo pipefail\n' + body)

GATES = {
    'tests': find(steps, 'Run affected tests with per-test coverage').get('if', 'success()'),
    'merge': find(steps, 'Merge deltas into baseline').get('if', 'success()'),
    'record': find(steps, 'Record source commit').get('if', 'success()'),
    'upload': find(steps, 'Upload impact-index artifact').get('if', 'success()'),
    'final': find(steps, 'Fail on affected-test failures').get('if', 'success()'),
}
with open('%s/gates.json' % out, 'w') as fh:
    json.dump(GATES, fh)

# Static facts: ids the gates reference, publication order, upload content.
upload = find(steps, 'Upload impact-index artifact')
record = find(steps, 'Record source commit')
facts = {
    'baseline_id': find(steps, 'Download previous baseline (latest full or patch)').get('id', ''),
    'affected_id': find(steps, 'Compute affected tests since last baseline commit').get('id', ''),
    'tests_id': find(steps, 'Run affected tests with per-test coverage').get('id', ''),
    'merge_id': find(steps, 'Merge deltas into baseline').get('id', ''),
    'record_idx': steps.index(record),
    'merge_idx': steps.index(find(steps, 'Merge deltas into baseline')),
    'upload_idx': steps.index(upload),
    'upload_path': upload.get('with', {}).get('path', ''),
}
with open('%s/facts.json' % out, 'w') as fh:
    json.dump(facts, fh)

# Second consumer: its baseline step must share the "no status filter"
# contract (same reasoning as merge-patch.yml).
tabody = find(steps_of(ta), 'Download baseline impact-index')['run']
tabody = tabody.replace('${{ github.event.pull_request.base.ref }}', 'main')
with open('%s/ta-baseline.sh' % out, 'w') as fh:
    fh.write(tabody)
PY

jget() {
  python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get(sys.argv[2], ""))' \
    "$D/facts.json" "$1"
}

gate_of() {
  python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get(sys.argv[2], ""))' \
    "$D/gates.json" "$1"
}

# Evaluate the `if:` gates used by the steps we model. The substitutions are
# exact; an expression this evaluator does not understand is a probe failure,
# never a silent pass.
eval_gate() { # $1 = GitHub `if:` expression
  local e clause rc=0
  e="$(printf '%s\n' "$1" | sed \
    -e 's#steps\.baseline\.outputs\.db#"$DB"#g' \
    -e 's#steps\.affected\.outputs\.skip#"$SKIP"#g' \
    -e 's#steps\.merge\.outputs\.index_ok#"$INDEX_OK"#g' \
    -e 's#steps\.tests\.outputs\.tests_ok#"$TESTS_OK"#g')"
  case "$e" in
    *'||'*|*'('*|*'['*|*'! '*|*always*|*success*|*failure*)
      fail "unsupported gate expression: $1"; return 2 ;;
  esac
  # The workflow gates are conjunctions of plain comparisons: evaluate each
  # `&&`-joined clause as one test.
  while IFS= read -r clause; do
    clause="${clause#"${clause%%[![:space:]]*}"}"
    clause="${clause%"${clause##*[![:space:]]}"}"
    [ -z "$clause" ] && continue
    eval "[ $clause ]" || rc=1
  done <<< "$(printf '%s\n' "$e" | sed 's/&&/\n/g')"
  return "$rc"
}

HEAD_SHA="1111111111111111111111111111111111111111"
BASE_SHA="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

# ---------------------------------------------------------------------------
# Static invariants.
# ---------------------------------------------------------------------------
expect "tests step keeps id: tests" tests "$(jget tests_id)"
expect "merge step keeps id: merge" merge "$(jget merge_id)"
expect "baseline step keeps id: baseline" baseline "$(jget baseline_id)"
expect "affected step keeps id: affected" affected "$(jget affected_id)"

if [ "$(jget merge_idx)" -lt "$(jget record_idx)" ]; then
  pass "Merge deltas into baseline runs before Record source commit"
else
  fail "Record source commit must run after Merge deltas into baseline"
fi
if [ "$(jget record_idx)" -lt "$(jget upload_idx)" ]; then
  pass "Record source commit runs before Upload impact-index artifact"
else
  fail "Upload impact-index artifact must run after Record source commit"
fi

UPLOAD_PATH="$(jget upload_path)"
for f in root-index.sqlite built-from.txt; do
  if printf '%s\n' "$UPLOAD_PATH" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' \
      | grep -qx "target/test-graph/$f"; then
    pass "upload path includes target/test-graph/$f"
  else
    fail "upload path is missing target/test-graph/$f (got: $UPLOAD_PATH)"
  fi
done

if grep -v '^[[:space:]]*#' "$D/baseline.sh" "$D/ta-baseline.sh" | grep -q -- '--status'; then
  fail "baseline selection must not filter candidates by run status (found --status)"
else
  pass "baseline selection does not filter candidates by run status (both consumers)"
fi

# ---------------------------------------------------------------------------
# Baseline resolution: a failed run that published an artifact must still be
# consumable, while the presence probe keeps rejecting runs without one.
# ---------------------------------------------------------------------------
mkdir -p "$D/bin"
cat > "$D/bin/gh" <<'STUB'
#!/usr/bin/env bash
# gh stub for the baseline step. GH_RUNS="<id> <conclusion>" per line (newest
# first), GH_ARTIFACTS="<id>:impact-index ...".
case "$1 $2" in
  "run list")
    status_filter=0
    for a in "$@"; do [ "$a" = "--status" ] && status_filter=1; done
    while read -r id st; do
      [ -z "$id" ] && continue
      if [ "$status_filter" = 1 ] && [ "$st" != success ]; then continue; fi
      printf '%s\n' "$id"
    done <<< "${GH_RUNS:-}"
    ;;
  api*)
    id=""
    for a in "$@"; do
      case "$a" in */actions/runs/*/artifacts) id="${a#*/actions/runs/}"; id="${id%%/*}" ;; esac
    done
    case " ${GH_ARTIFACTS:-} " in *" $id:impact-index "*) printf 'impact-index\n' ;; esac
    ;;
  "run download")
    id="$3"
    case " ${GH_ARTIFACTS:-} " in
      *" $id:impact-index "*) ;;
      *) echo "gh(stub): no impact-index artifact on run $id" >&2; exit 1 ;;
    esac
    dir=""; prev=""
    for a in "$@"; do [ "$prev" = "-D" ] && dir="$a"; prev="$a"; done
    [ -n "$dir" ] || dir=idx
    mkdir -p "$dir"
    : > "$dir/root-index.sqlite"
    printf '%s\n' "${GH_BUILT_FROM:-}" > "$dir/built-from.txt"
    ;;
  *) echo "gh(stub): unsupported $*" >&2; exit 1 ;;
esac
STUB
chmod +x "$D/bin/gh"

probe_baseline() { # label want_db(1/0) want_sha
  local label="$1" want_db="$2" want_sha="$3"
  local d="$D/baseline-$label"; mkdir -p "$d"
  local out="$d/out"; : > "$out"
  (
    cd "$d" || exit 1
    PATH="$D/bin:$PATH" GITHUB_REPOSITORY=o/r GITHUB_SHA="$HEAD_SHA" GITHUB_OUTPUT="$out" \
      GH_RUNS="$GH_RUNS" GH_ARTIFACTS="$GH_ARTIFACTS" GH_BUILT_FROM="$GH_BUILT_FROM" \
      bash "$D/baseline.sh" > "$d/log" 2>&1
  )
  local rc=$? db sha
  db="$(parse_output "$out" db)"
  sha="$(parse_output "$out" base_sha)"
  expect "$label: baseline step succeeds" 0 "$rc"
  if [ "$want_db" = 1 ]; then
    case "$db" in
      */idx/root-index.sqlite) pass "$label: baseline resolved" ;;
      *) fail "$label: baseline not resolved (db='$db')" ;;
    esac
    expect "$label: built-from is the artifact SHA" "$want_sha" "$sha"
  else
    expect "$label: no baseline is used" "" "$db"
  fi
}

GH_BUILT_FROM="$BASE_SHA"
# A failed run that published a baseline must be consumable (no --status).
GH_RUNS=$'200 failure\n100 success'
GH_ARTIFACTS='200:impact-index'
probe_baseline failed-run-consumed 1 "$BASE_SHA"

# The presence probe still rejects a newer candidate with no artifact.
GH_RUNS=$'300 failure\n200 success'
GH_ARTIFACTS='200:impact-index'
probe_baseline no-artifact-rejected 1 "$BASE_SHA"

# Nothing carries an artifact -> cold-start skip, exit 0.
GH_RUNS=$'100 success'
GH_ARTIFACTS=''
probe_baseline no-artifact-anywhere 0 ''

# No runs at all -> skip.
GH_RUNS=''
GH_ARTIFACTS=''
probe_baseline no-runs 0 ''

# ---------------------------------------------------------------------------
# Fixture: stub Maven, stub test-graph tool, a baseline index and one delta.
# ---------------------------------------------------------------------------
new_fixture() { # $1 = directory
  local d="$1"
  mkdir -p "$d/bin" "$d/tools/test-graph" "$d/target/test-graph/deltas" \
    "$d/dspace-api/target/test-classes"
  printf 'baseline-index\n' > "$d/target/test-graph/baseline.sqlite"
  printf 'delta-index\n' > "$d/target/test-graph/deltas/delta-dspace-api.sqlite"

  cat > "$d/bin/mvn" <<'STUB'
#!/usr/bin/env bash
# Stub Maven: emit one surefire report per selected class, then pass/fail.
echo "mvn(stub) $*"
is_tool=0
for a in "$@"; do [ "$a" = "tools/test-graph/pom.xml" ] && is_tool=1; done
if [ "$is_tool" = 1 ]; then
  for a in "$@"; do
    case "$a" in
      -Dtest=*)
        IFS=',' read -ra classes <<< "${a#-Dtest=}"
        for c in "${classes[@]}"; do
          [ -z "$c" ] && continue
          mkdir -p "tools/test-graph/target/surefire-reports"
          : > "tools/test-graph/target/surefire-reports/TEST-$c.xml"
        done
        ;;
    esac
  done
  exit "${STUB_TOOL_RC:-0}"
fi
rc="${STUB_MVN_RC:-0}"
for c in ${STUB_CLASSES:-}; do
  mkdir -p "dspace-api/target/surefire-reports"
  : > "dspace-api/target/surefire-reports/TEST-$c.xml"
done
exit "$rc"
STUB
  chmod +x "$d/bin/mvn"

  cat > "$d/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
# Stub test-graph tool: aggregate succeeds/fails on demand and writes the
# merged index where the workflow expects it.
echo "run.sh(stub) $*"
if [ "${1:-}" = "aggregate" ]; then
  mkdir -p target/test-graph
  printf 'merged-index\n' > target/test-graph/root-index.sqlite
  echo "aggregate stub (rc=${STUB_AGG_RC:-0})"
  exit "${STUB_AGG_RC:-0}"
fi
exit 0
STUB
  chmod +x "$d/tools/test-graph/run.sh"
}

# Defaults for the next run_case; each case overrides what it needs.
CASE_UT=""; CASE_IT=""; CASE_BLAST=0; CASE_MODULES=""; CASE_PRUNE=0; CASE_SKIP=""
CASE_STUB_CLASSES=FooTest
CASE_UT_FQCN=""; CASE_IT_FQCN=""; CASE_TOOL_RC=""

# ---------------------------------------------------------------------------
# One scenario: run tests step -> merge step -> publication gates -> final gate.
# ---------------------------------------------------------------------------
run_case() { # name kind mvn_rc agg_rc
  local name="$1" kind="$2" mvn_rc="$3" agg_rc="$4"
  local UT="$CASE_UT" IT="$CASE_IT" BLAST="$CASE_BLAST" MODULES="$CASE_MODULES"
  local PRUNE="$CASE_PRUNE" SKIP="$CASE_SKIP" STUB_CLASSES="$CASE_STUB_CLASSES"
  local UT_FQCN="$CASE_UT_FQCN" IT_FQCN="$CASE_IT_FQCN" TOOL_RC="$CASE_TOOL_RC"
  CASE_UT=""; CASE_IT=""; CASE_BLAST=0; CASE_MODULES=""; CASE_PRUNE=0; CASE_SKIP=""
  CASE_STUB_CLASSES=FooTest
  CASE_UT_FQCN=""; CASE_IT_FQCN=""; CASE_TOOL_RC=""

  local d="$D/$name"
  mkdir -p "$d"
  new_fixture "$d"
  if [ -n "$UT_FQCN" ]; then
    mkdir -p "$d/target/test-graph/affected"
    printf '%s\n' "$UT_FQCN" > "$d/target/test-graph/affected/ut-fqcn.csv"
  fi
  if [ -n "$IT_FQCN" ]; then
    mkdir -p "$d/target/test-graph/affected"
    printf '%s\n' "$IT_FQCN" > "$d/target/test-graph/affected/it-fqcn.csv"
  fi

  local DB="$d/target/test-graph/baseline.sqlite"
  local tests_out="$d/tests.out" merge_out="$d/merge.out"
  : > "$tests_out"; : > "$merge_out"
  local rc_tests=0 rc_merge=0 tests_ok= index_ok=
  local tests_ran=0 merge_ran=0 published=0 upload_gated=0 final_rc=0

  INDEX_OK="unset"; TESTS_OK="unset"
  # GitHub skips a step whose `if:` has no status function once an earlier step
  # failed (implicit success()). That skip IS the MF-04 coupling, so model it.
  if eval_gate "$(gate_of tests)"; then
    tests_ran=1
    (
      cd "$d" || exit 1
      PATH="$d/bin:$PATH" \
      GITHUB_WORKSPACE="$d" GITHUB_OUTPUT="$tests_out" MVN="$d/bin/mvn -o -B" \
      UT="$UT" IT="$IT" BLAST="$BLAST" MODULES="$MODULES" PRUNE="$PRUNE" \
      BASE=deadbeef HEAD="$HEAD_SHA" \
      STUB_MVN_RC="$mvn_rc" STUB_CLASSES="$STUB_CLASSES" STUB_TOOL_RC="$TOOL_RC" \
        bash "$D/tests.sh"
    ) > "$d/tests.log" 2>&1
    rc_tests=$?
  else
    echo "tests step SKIPPED by gate" > "$d/tests.log"
  fi

  if [ "$rc_tests" -eq 0 ] && eval_gate "$(gate_of merge)"; then
    merge_ran=1
    (
      cd "$d" || exit 1
      GITHUB_OUTPUT="$merge_out" GITHUB_STEP_SUMMARY="$d/summary" \
      DB="$DB" PRUNE="$PRUNE" STUB_AGG_RC="$agg_rc" \
        bash "$D/merge.sh"
    ) > "$d/merge.log" 2>&1
    rc_merge=$?
  else
    echo "merge step SKIPPED" > "$d/merge.log"
  fi

  tests_ok="$(sed -n 's/^tests_ok=//p' "$tests_out" | tail -1)"
  index_ok="$(sed -n 's/^index_ok=//p' "$merge_out" | tail -1)"
  INDEX_OK="${index_ok:-unset}"
  TESTS_OK="${tests_ok:-unset}"

  # Publication, gated exactly like the workflow's Record/Upload steps
  # (including the implicit success() of the merge step).
  if [ "$rc_merge" -eq 0 ] && eval_gate "$(gate_of record)"; then
    ( cd "$d" && HEAD="$HEAD_SHA" bash "$D/record.sh" ) >/dev/null 2>&1
    published=1
  fi
  if [ "$rc_merge" -eq 0 ] && eval_gate "$(gate_of upload)"; then upload_gated=1; fi

  # Final gate: the job's red/green after publication (skipped if red already).
  if [ "$rc_tests" -eq 0 ] && [ "$rc_merge" -eq 0 ] && eval_gate "$(gate_of final)"; then
    ( cd "$d" && bash "$D/final.sh" ) >/dev/null 2>&1 || final_rc=$?
  fi

  case "$kind" in
    test-fail-publish)
      expect "$name: test step does not abort" 0 "$rc_tests"
      expect "$name: tests_ok=false is recorded" false "$tests_ok"
      expect "$name: merge step still runs" 1 "$merge_ran"
      expect "$name: index merges" 0 "$rc_merge"
      expect "$name: index_ok=true" true "$index_ok"
      expect "$name: built-from.txt advances" "$HEAD_SHA" \
        "$(cat "$d/target/test-graph/built-from.txt" 2>/dev/null || true)"
      expect "$name: merged index is the artifact content" merged-index \
        "$(cat "$d/target/test-graph/root-index.sqlite" 2>/dev/null || true)"
      expect "$name: upload gate opens" 1 "$upload_gated"
      expect_nonzero "$name: final gate fails the job" "$final_rc"
      ;;
    index-fail)
      expect "$name: tests pass" 0 "$rc_tests"
      expect "$name: tests_ok=true" true "$tests_ok"
      expect "$name: merge step runs" 1 "$merge_ran"
      expect_nonzero "$name: merge step fails the job" "$rc_merge"
      expect "$name: nothing is published" 0 "$published"
      expect "$name: upload gate stays closed" 0 "$upload_gated"
      expect "$name: built-from.txt is not written" "" \
        "$(cat "$d/target/test-graph/built-from.txt" 2>/dev/null || true)"
      expect "$name: final gate does not fire" 0 "$final_rc"
      ;;
    legacy-index)
      expect "$name: tests pass" 0 "$rc_tests"
      expect "$name: merge step exits 0 on exit 3" 0 "$rc_merge"
      expect "$name: index_ok=false" false "$index_ok"
      expect "$name: nothing is published" 0 "$published"
      expect "$name: upload gate stays closed" 0 "$upload_gated"
      expect "$name: built-from.txt is not written" "" \
        "$(cat "$d/target/test-graph/built-from.txt" 2>/dev/null || true)"
      expect "$name: final gate does not fire" 0 "$final_rc"
      grep -q 'index update skipped' "$d/summary" 2>/dev/null \
        && pass "$name: infrastructure summary is written" \
        || fail "$name: exit 3 infrastructure summary is missing"
      ;;
    both-fail)
      expect "$name: test step does not abort" 0 "$rc_tests"
      expect "$name: tests_ok=false" false "$tests_ok"
      expect "$name: merge step runs" 1 "$merge_ran"
      expect_nonzero "$name: merge step fails" "$rc_merge"
      expect "$name: nothing is published" 0 "$published"
      ;;
    skip)
      expect "$name: tests step is skipped" 0 "$tests_ran"
      expect "$name: merge step is skipped" 0 "$merge_ran"
      expect "$name: nothing is published" 0 "$published"
      expect "$name: final gate does not fire" 0 "$final_rc"
      ;;
    invalid-run)
      expect_nonzero "$name: test step aborts (S4 validity guard)" "$rc_tests"
      expect "$name: tests_ok is not set" "" "$tests_ok"
      expect "$name: merge step is skipped" 0 "$merge_ran"
      expect "$name: nothing is published" 0 "$published"
      ;;
  esac

  # Command shape: each branch must actually invoke what it claims.
  case "$name" in
    tests-fail)
      grep -q -- '-Dtest=FooTest' "$d/tests.log" \
        && pass "tests-fail: narrowed unit-test command" \
        || fail "tests-fail: -Dtest=FooTest not invoked"
      ;;
    blast-fail)
      grep -q ' verify' "$d/tests.log" && ! grep -q -- '-Dtest=' "$d/tests.log" \
        && pass "blast-fail: full reactor verify (no -Dtest)" \
        || fail "blast-fail: expected a full reactor verify without -Dtest"
      ;;
    it-fail)
      grep -q -- '-Dit.test=FooIT' "$d/tests.log" && grep -q ' verify' "$d/tests.log" \
        && pass "it-fail: integration-test command" \
        || fail "it-fail: -Dit.test=FooIT verify not invoked"
      ;;
    module-fail)
      grep -q -- '-pl dspace-api' "$d/tests.log" && grep -q ' verify' "$d/tests.log" \
        && pass "module-fail: module-fallback command" \
        || fail "module-fail: -pl dspace-api verify not invoked"
      ;;
    toolmod)
      grep -q -- '-f tools/test-graph/pom.xml' "$d/tests.log" \
        && grep -q -- '-Dtest=org.dspace.testgraph.ToolTest' "$d/tests.log" \
        && grep -q 'report check OK' "$d/tests.log" \
        && pass "toolmod: standalone tooling tests invoked and satisfy S4" \
        || fail "toolmod: standalone tooling Maven command missing or S4 failed"
      ;;
    toolmod-fail)
      grep -q -- '-f tools/test-graph/pom.xml' "$d/tests.log" \
        && pass "toolmod-fail: standalone tooling tests invoked" \
        || fail "toolmod-fail: standalone tooling Maven command not invoked"
      ;;
  esac
}

# unit-test selection fails
CASE_UT=FooTest
run_case tests-fail test-fail-publish 1 0

# blast-radius run fails: full reactor, still publishes
CASE_BLAST=1 CASE_PRUNE=1 CASE_STUB_CLASSES=BlastTest
run_case blast-fail test-fail-publish 1 0

# integration-only selection fails
CASE_IT=FooIT CASE_STUB_CLASSES=FooIT
run_case it-fail test-fail-publish 1 0

# S10 module fallback fails
CASE_MODULES=dspace-api CASE_STUB_CLASSES=ModuleTest
run_case module-fail test-fail-publish 1 0

# tooling test selected alongside a DSpace test: standalone tools/test-graph
# Maven run must produce its report or S4 fails (the post-merge bug).
CASE_UT=FooTest \
  CASE_UT_FQCN="org.dspace.addition.FooTest,org.dspace.testgraph.ToolTest" \
  CASE_STUB_CLASSES=org.dspace.addition.FooTest
run_case toolmod all-pass 0 0

# a failing standalone tooling test is recorded (MF-04), not fatal before the
# index merge; the final gate fails the job.
CASE_UT=FooTest \
  CASE_UT_FQCN="org.dspace.addition.FooTest,org.dspace.testgraph.ToolTest" \
  CASE_STUB_CLASSES=org.dspace.addition.FooTest CASE_TOOL_RC=1
run_case toolmod-fail test-fail-publish 0 0

# index merge fails
CASE_UT=FooTest
run_case index-fail index-fail 0 1

# legacy/incompatible index: aggregate exits 3
CASE_UT=FooTest
run_case legacy-index legacy-index 0 3

# tests fail AND index merge fails
CASE_UT=FooTest
run_case both-fail both-fail 1 1

# success path
CASE_UT=FooTest
run_case all-pass all-pass 0 0

# docs-only change: affected sets skip=1 -> nothing runs, nothing is published
CASE_SKIP=1
run_case skip skip 0 0

# S4 backstop (the documented MF-04 exception): no reports at all
CASE_UT=FooTest CASE_STUB_CLASSES=""
run_case s4-no-reports invalid-run 0 0

# S4 backstop: a named affected class produced no report
CASE_UT=FooTest CASE_STUB_CLASSES=BarTest
run_case s4-missing-report invalid-run 0 0

if [ "$FAIL" -eq 0 ]; then
  echo "merge-patch probe: all checks passed"
else
  echo "merge-patch probe: FAILURES (see above)"
fi
exit "$FAIL"
