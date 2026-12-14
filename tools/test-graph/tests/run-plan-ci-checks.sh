#!/usr/bin/env bash
# Static checks for the plan path's CI wiring in test-affected.yml.
#
# Asserts, on the workflow text:
#   - history persistence: a guarded `test-history` download feeds
#     ExecuteCommand --history/--retention only when the file exists, and the
#     updated history is uploaded again with always();
#   - step-level timeouts on the plan generation/execution and on the history
#     download/upload steps, sized below the job timeout;
#   - a per-PR concurrency group with an explicit cancel-in-progress policy;
#   - the cancellation/retry JUnit test (no partial JSON, retry completes).
#
# The workflow is intentionally checked as text: parsing YAML would need a
# Python dependency at this layer, and the project's other probes (e.g.
# run-index-checks.sh) are plain bash too.
#
# Exit codes: 0 all checks passed, 1 at least one failed.
#
# Usage: bash tools/test-graph/tests/run-plan-ci-checks.sh
set -uo pipefail

REPO="$(cd "$(dirname "$0")/../../.." && pwd)"
YML="$REPO/.github/workflows/test-affected.yml"
TEST_JAVA="$REPO/tools/test-graph/src/test/java/org/dspace/testgraph/scheduler/ExecuteCommandTest.java"

PASS=0
FAILN=0
ok() { PASS=$((PASS + 1)); printf 'PASS %s\n' "$1"; }
no() {
  FAILN=$((FAILN + 1))
  printf 'FAIL %s\n' "$1"
  [ -n "${2:-}" ] && printf '     %s\n' "$2"
}
expect_contains() { # name needle haystack
  case "$3" in
    *"$2"*) ok "$1" ;;
    *) no "$1" "missing '$2'" ;;
  esac
}
expect_not_contains() { # name needle haystack
  case "$3" in
    *"$2"*) no "$1" "unexpected '$2'" ;;
    *) ok "$1" ;;
  esac
}

if [ ! -f "$YML" ]; then
  echo "FAIL test-affected.yml not found at $YML"
  exit 1
fi
if [ ! -f "$TEST_JAVA" ]; then
  echo "FAIL ExecuteCommandTest.java not found at $TEST_JAVA"
  exit 1
fi
YML_TEXT="$(cat "$YML")"

# step_body <name>: lines of one workflow step, up to the next step or the end
# of the jobs section. Steps are the only entries at six-space indentation.
step_body() { # $1=step name
  awk -v want="$1" '
    /^      - name: / {
      name = $0
      sub(/^      - name: /, "", name)
      sub(/[[:space:]]+$/, "", name)
      if (inside) exit
      inside = (name == want)
      next
    }
    inside && /^[^ ]/ { exit }
    inside { print }
  ' "$YML"
}

PLAN_GEN="$(step_body 'Generate execution plan')"
PLAN_RUN="$(step_body 'Execute execution plan')"
HIST_DL="$(step_body 'Download test history')"
HIST_UP="$(step_body 'Upload test history')"

# ---- (a) history persistence ------------------------------------------------
[ -n "$HIST_DL" ] && ok "history download step exists" \
  || no "history download step exists" "no 'Download test history' step"
[ -n "$HIST_UP" ] && ok "history upload step exists" \
  || no "history upload step exists" "no 'Upload test history' step"

expect_contains "history download never fails the job" \
  "continue-on-error: true" "$HIST_DL"
expect_contains "history download fetches an artifact from an earlier run" \
  "gh run download" "$HIST_DL"
expect_contains "history download targets the test-history artifact" \
  "-n test-history" "$HIST_DL"
expect_contains "history download takes the head branch through env" \
  'HEAD_BRANCH: ${{ github.event.pull_request.head.ref }}' "$HIST_DL"
expect_contains "history download uses the env branch, quoted" \
  '--branch "$HEAD_BRANCH"' "$HIST_DL"
expect_not_contains "history download never inlines an expression in shell" \
  '--branch "${{' "$HIST_DL"
expect_contains "history download warns on a gh run list failure" \
  "gh run list failed" "$HIST_DL"
expect_contains "history download warns on a gh run download failure" \
  'test history download from run $RUN_ID failed' "$HIST_DL"
expect_contains "history download is behind the plan flag" \
  "if: env.TEST_GRAPH_PLAN == 'true'" "$HIST_DL"

expect_contains "plan consumer uses the known history path" \
  'HISTORY_FILE="$HISTORY_DIR/test-history.db"' "$PLAN_RUN"
expect_contains "plan consumer creates the history directory" \
  'mkdir -p "$HISTORY_DIR"' "$PLAN_RUN"
expect_contains "plan consumer passes --history" \
  'HISTORY_ARGS=(--history "$HISTORY_FILE"' "$PLAN_RUN"
expect_contains "plan consumer passes --retention" \
  "--retention 20,30" "$PLAN_RUN"
expect_contains "plan consumer expands the history args" \
  '"${HISTORY_ARGS[@]}"' "$PLAN_RUN"
expect_not_contains "plan consumer is not gated on a pre-existing file" \
  '[ -f "$HISTORY_FILE" ]' "$PLAN_RUN"
expect_not_contains "plan generation never receives history flags" \
  "--history" "$PLAN_GEN"

expect_contains "history upload runs even after a failure" \
  "always()" "$HIST_UP"
expect_contains "history upload is not gated on a downloaded file" \
  "if: always() && env.TEST_GRAPH_PLAN == 'true'" "$HIST_UP"
expect_not_contains "history upload has no step-output guard" \
  "steps.history.outputs.file" "$HIST_UP"
expect_contains "history upload republishes the test-history artifact" \
  "name: test-history" "$HIST_UP"
expect_contains "history upload publishes the known directory" \
  "path: target/test-graph/history" "$HIST_UP"
expect_contains "history upload tolerates a missing file" \
  "if-no-files-found: ignore" "$HIST_UP"
expect_contains "history upload never fails the job" \
  "continue-on-error: true" "$HIST_UP"

# ---- (b) step-level timeouts ------------------------------------------------
for STEP in "Generate execution plan" "Execute execution plan" \
            "Download test history" "Upload test history"; do
  BODY="$(step_body "$STEP")"
  # No `grep -q` in the pipeline: with pipefail the early exit can SIGPIPE the
  # producer and turn a real match into a failure.
  TIMEOUT_LINE="$(printf '%s\n' "$BODY" \
    | grep -E '^[[:space:]]+timeout-minutes: [0-9]+$' | head -1 || true)"
  if [ -n "$TIMEOUT_LINE" ]; then
    ok "step timeout present: $STEP"
  else
    no "step timeout present: $STEP" "no timeout-minutes"
  fi
done
expect_contains "job timeout is still the overall bound" \
  "timeout-minutes: 360" "$YML_TEXT"
JOB_TIMEOUT=360
CAP_SUM=0
for STEP in "Generate execution plan" "Execute execution plan" \
            "Download test history" "Upload test history"; do
  STEP_TIMEOUT="$(step_body "$STEP" \
    | grep -E '^[[:space:]]+timeout-minutes: [0-9]+$' | head -1 | awk '{print $2}' || true)"
  if [ -n "$STEP_TIMEOUT" ] && [ "$STEP_TIMEOUT" -le "$JOB_TIMEOUT" ]; then
    ok "step timeout within the job timeout: $STEP ($STEP_TIMEOUT <= $JOB_TIMEOUT)"
  else
    no "step timeout within the job timeout: $STEP" \
      "got '${STEP_TIMEOUT:-none}', job timeout $JOB_TIMEOUT"
  fi
  CAP_SUM=$((CAP_SUM + ${STEP_TIMEOUT:-0}))
done
# The plan-path caps must not consume the job budget the legacy run needs
# before the always() uploads: keep at least half of the 360 minutes free.
if [ "$CAP_SUM" -le 180 ]; then
  ok "plan-path caps leave the legacy run half the job budget (sum $CAP_SUM <= 180)"
else
  no "plan-path caps leave the legacy run half the job budget" \
    "the four caps sum to $CAP_SUM > 180 of $JOB_TIMEOUT minutes"
fi

# ---- (c) concurrency -------------------------------------------------------
CONCURRENCY="$(awk '/^concurrency:/ { inside = 1 } inside && /^[a-zA-Z]/ && !/^concurrency:/ { exit } inside { print }' "$YML")"
[ -n "$CONCURRENCY" ] && ok "workflow-level concurrency block exists" \
  || no "workflow-level concurrency block exists" "no top-level concurrency:"
expect_contains "concurrency group is keyed by the pull request number" \
  "pull_request.number" "$CONCURRENCY"
expect_contains "concurrency policy is explicit" \
  "cancel-in-progress: false" "$CONCURRENCY"
if grep -B8 '^concurrency:' "$YML" | grep -E '^#.*(cancel|supersede)' >/dev/null; then
  ok "concurrency choice is justified by a comment"
else
  no "concurrency choice is justified by a comment" "no comment above the block"
fi

# ---- (c) cancellation/retry JUnit test --------------------------------------
TEST_BODY="$(awk '/void interruptedRunPublishesNoPartialJsonAndTheRetryCompletes\(/ { inside = 1 }
                  inside { print } inside && /^    }$/ { exit }' "$TEST_JAVA")"
[ -n "$TEST_BODY" ] && ok "cancellation/retry JUnit test exists" \
  || no "cancellation/retry JUnit test exists" "method not found in ExecuteCommandTest"
expect_contains "the test interrupts mid-run" "Thread.currentThread().interrupt()" "$TEST_BODY"
expect_contains "the test asserts the interrupted attempt reports every identity" \
  "reports every selected identity" "$TEST_BODY"
expect_contains "the test parses the published results (never a partial JSON)" \
  "ExecuteCommand.parseResults" "$TEST_BODY"
expect_contains "the test retries and expects a complete run" \
  "ExecuteCommand.EXIT_SUCCESS" "$TEST_BODY"
expect_contains "the test asserts no FAILED row survives the retry" \
  "row.state() == ExecutionState.DONE" "$TEST_BODY"

# ---- history learning (MF-19) ----------------------------------------------
TEST_TEXT="$(cat "$TEST_JAVA")"
expect_contains "a test proves the run is recorded and the next run ranks by it" \
  "historyRecordsThisRunAndTheNextRunRanksByIt" "$TEST_TEXT"
expect_contains "a test proves an unusable store degrades instead of gating" \
  "unusableHistoryIsAWarningNotAGate" "$TEST_TEXT"
expect_contains "a test proves a history write failure is not a gate" \
  "historyWriteFailureIsAWarningNotAGate" "$TEST_TEXT"
expect_contains "a test keeps the backup outside the uploaded directory" \
  "history-unusable/test-history.db.unusable" "$TEST_TEXT"
expect_contains "a test asserts the uploaded history directory stays clean" \
  "the uploaded history directory must stay clean" "$TEST_TEXT"
EXECUTE_JAVA="$REPO/tools/test-graph/src/main/java/org/dspace/testgraph/scheduler/ExecuteCommand.java"
expect_contains "ExecuteCommand records verdicts into the history store" \
  "history.save(new TestExecution(" "$(cat "$EXECUTE_JAVA")"

# ---- summary ---------------------------------------------------------------
echo
echo "$PASS passed, $FAILN failed"
[ "$FAILN" -eq 0 ]
