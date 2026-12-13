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
# tools/test-graph/run.sh) in throwaway fixtures:
#
#   tests-fail  affected tests fail -> the test step does not abort
#               (tests_ok=false), the merge still succeeds (index_ok=true),
#               built-from.txt advances and the artifact content exists, and
#               the final gate fails the job.
#   index-fail  tests pass, the index merge fails -> the merge step exits
#               non-zero (job red) and nothing is published.
#   both-fail   tests fail AND the index merge fails -> nothing is published,
#               the merge step fails (the job is red for either reason).
#   all-pass    both succeed -> published, and the final gate does not fire.
#
# Network-free and deterministic: no Maven, no gh, no network.
#
# Usage: tools/test-graph/tests/run-merge-patch-checks.sh
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
WF="$ROOT/.github/workflows/merge-patch.yml"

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

command -v python3 >/dev/null 2>&1 || { echo "SKIP: merge-patch probe needs python3"; exit 0; }
python3 -c 'import yaml' 2>/dev/null || { echo "SKIP: merge-patch probe needs PyYAML"; exit 0; }

D="$(newtmp)"

# ---------------------------------------------------------------------------
# Extract the decision bodies + gates from the real workflow.
# ---------------------------------------------------------------------------
python3 - "$WF" "$D" <<'PY' || { fail "could not extract the merge-patch decision bodies from $WF"; exit 1; }
import json
import sys

import yaml

wf, out = sys.argv[1], sys.argv[2]
with open(wf) as fh:
    doc = yaml.safe_load(fh)
steps = doc['jobs']['patch']['steps']


def find(name):
    for step in steps:
        if step.get('name') == name:
            return step
    raise SystemExit('missing step: %s' % name)


# The probe supplies these through the environment; CI supplies them as
# expressions. Keeping the substitution mechanical means the probe runs the
# workflow's own logic, not a copy.
REPL = [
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
    'tests.sh': 'Run affected tests with per-test coverage',
    'merge.sh': 'Merge deltas into baseline',
    'record.sh': 'Record source commit',
    'final.sh': 'Fail on affected-test failures',
}
for fname, stepname in BODIES.items():
    body = find(stepname).get('run')
    if not body:
        raise SystemExit('step has no run body: %s' % stepname)
    for expr, var in REPL:
        body = body.replace(expr, var)
    with open('%s/%s' % (out, fname), 'w') as fh:
        fh.write('set -euo pipefail\n' + body)

GATES = {
    'record': find('Record source commit').get('if', 'always()'),
    'upload': find('Upload impact-index artifact').get('if', 'always()'),
    'final': find('Fail on affected-test failures').get('if', 'always()'),
}
with open('%s/gates.json' % out, 'w') as fh:
    json.dump(GATES, fh)
PY

gate_of() {
  python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get(sys.argv[2], ""))' \
    "$D/gates.json" "$1"
}

# Evaluate the simple `[ <var> == '<value>' ]` gates used by the publication
# steps, against INDEX_OK / TESTS_OK. Anything richer is a probe failure: the
# probe must not silently mis-evaluate a gate.
eval_gate() { # $1 = GitHub `if:` expression
  local e="$1"
  e="${e//steps.merge.outputs.index_ok/\$INDEX_OK}"
  e="${e//steps.tests.outputs.tests_ok/\$TESTS_OK}"
  case "$e" in
    *'&&'*|*'||'*|*'('*|*'! '*)
      fail "unsupported gate expression: $1"; return 2 ;;
  esac
  eval "[ $e ]"
}

INDEX_OK="${INDEX_OK:-unset}"
TESTS_OK="${TESTS_OK:-unset}"

HEAD_SHA="1111111111111111111111111111111111111111"

# ---------------------------------------------------------------------------
# Fixture: stub Maven, stub test-graph tool, a baseline index and one delta.
# ---------------------------------------------------------------------------
new_fixture() { # $1 = directory
  local d="$1"
  mkdir -p "$d/bin" "$d/tools/test-graph" "$d/target/test-graph/deltas"
  printf 'baseline-index\n' > "$d/target/test-graph/baseline.sqlite"
  printf 'delta-index\n' > "$d/target/test-graph/deltas/delta-dspace-api.sqlite"

  cat > "$d/bin/mvn" <<'STUB'
#!/usr/bin/env bash
# Stub Maven: emit one surefire report per selected class, then pass/fail.
echo "mvn(stub) $*"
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

# ---------------------------------------------------------------------------
# One scenario: run tests step -> merge step -> publication gates.
# ---------------------------------------------------------------------------
run_case() { # name mvn_rc agg_rc
  local name="$1" mvn_rc="$2" agg_rc="$3"
  local d="$D/$name"
  mkdir -p "$d"
  new_fixture "$d"

  local tests_out="$d/tests.out" merge_out="$d/merge.out"
  : > "$tests_out"; : > "$merge_out"
  local rc_tests rc_merge tests_ok index_ok merge_ran=0 published=0 upload_gated=0 final_rc=0

  (
    cd "$d" || exit 1
    GITHUB_WORKSPACE="$d" GITHUB_OUTPUT="$tests_out" MVN="$d/bin/mvn -o -B" \
    UT=FooTest IT= BLAST=0 MODULES= PRUNE=0 BASE=deadbeef HEAD="$HEAD_SHA" \
    STUB_MVN_RC="$mvn_rc" STUB_CLASSES=FooTest \
      bash "$D/tests.sh"
  ) > "$d/tests.log" 2>&1
  rc_tests=$?

  # GitHub skips a step whose `if:` has no status function once an earlier step
  # failed (implicit success()). That skip IS the MF-04 coupling, so model it.
  if [ "$rc_tests" -eq 0 ]; then
    merge_ran=1
    (
      cd "$d" || exit 1
      GITHUB_OUTPUT="$merge_out" DB="$d/target/test-graph/baseline.sqlite" PRUNE=0 \
      STUB_AGG_RC="$agg_rc" \
        bash "$D/merge.sh"
    ) > "$d/merge.log" 2>&1
    rc_merge=$?
  else
    rc_merge=0
    echo "merge step SKIPPED: the test step failed (implicit success() gate)" > "$d/merge.log"
  fi

  tests_ok="$(sed -n 's/^tests_ok=//p' "$tests_out" | tail -1)"
  index_ok="$(sed -n 's/^index_ok=//p' "$merge_out" | tail -1)"
  INDEX_OK="${index_ok:-unset}"
  TESTS_OK="${tests_ok:-unset}"

  # Publication, gated exactly like the workflow's Record/Upload steps.
  if eval_gate "$(gate_of record)"; then
    ( cd "$d" && HEAD="$HEAD_SHA" bash "$D/record.sh" ) >/dev/null 2>&1
    published=1
  fi
  if eval_gate "$(gate_of upload)"; then upload_gated=1; fi

  # Final gate: the job's red/green after publication.
  if eval_gate "$(gate_of final)"; then
    ( cd "$d" && bash "$D/final.sh" ) >/dev/null 2>&1 || final_rc=$?
  fi

  case "$name" in
    tests-fail)
      expect "tests-fail: test step does not abort" 0 "$rc_tests"
      expect "tests-fail: tests_ok=false is recorded" false "$tests_ok"
      expect "tests-fail: merge step still runs" 1 "$merge_ran"
      expect "tests-fail: index merges" 0 "$rc_merge"
      expect "tests-fail: index_ok=true" true "$index_ok"
      expect "tests-fail: built-from.txt advances" "$HEAD_SHA" \
        "$(cat "$d/target/test-graph/built-from.txt" 2>/dev/null || true)"
      expect "tests-fail: merged index is the artifact content" merged-index \
        "$(cat "$d/target/test-graph/root-index.sqlite" 2>/dev/null || true)"
      expect "tests-fail: upload gate opens" 1 "$upload_gated"
      expect_nonzero "tests-fail: final gate fails the job" "$final_rc"
      ;;
    index-fail)
      expect "index-fail: tests pass" 0 "$rc_tests"
      expect "index-fail: tests_ok=true" true "$tests_ok"
      expect "index-fail: merge step runs" 1 "$merge_ran"
      expect_nonzero "index-fail: merge step fails the job" "$rc_merge"
      expect "index-fail: nothing is published" 0 "$published"
      expect "index-fail: upload gate stays closed" 0 "$upload_gated"
      expect "index-fail: built-from.txt is not written" "" \
        "$(cat "$d/target/test-graph/built-from.txt" 2>/dev/null || true)"
      expect "index-fail: final gate does not fire" 0 "$final_rc"
      ;;
    both-fail)
      expect "both-fail: test step does not abort" 0 "$rc_tests"
      expect "both-fail: tests_ok=false" false "$tests_ok"
      expect "both-fail: merge step runs" 1 "$merge_ran"
      expect_nonzero "both-fail: merge step fails" "$rc_merge"
      expect "both-fail: nothing is published" 0 "$published"
      ;;
    all-pass)
      expect "all-pass: tests pass" 0 "$rc_tests"
      expect "all-pass: tests_ok=true" true "$tests_ok"
      expect "all-pass: index merges" 0 "$rc_merge"
      expect "all-pass: index_ok=true" true "$index_ok"
      expect "all-pass: artifact is published" 1 "$published"
      expect "all-pass: built-from.txt advances" "$HEAD_SHA" \
        "$(cat "$d/target/test-graph/built-from.txt" 2>/dev/null || true)"
      expect "all-pass: final gate does not fire" 0 "$final_rc"
      ;;
  esac
}

run_case tests-fail 1 0
run_case index-fail 0 1
run_case both-fail 1 1
run_case all-pass 0 0

if [ "$FAIL" -eq 0 ]; then
  echo "merge-patch probe: all checks passed"
else
  echo "merge-patch probe: FAILURES (see above)"
fi
exit "$FAIL"
