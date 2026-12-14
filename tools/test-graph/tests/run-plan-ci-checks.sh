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

# step_line <name> <regex>: 1-based line of the first match inside the step.
step_line() { # $1=step name, $2=regex
  step_body "$1" | grep -nE "$2" | head -1 | cut -d: -f1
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
expect_contains "history download publishes the restored path" \
  'echo "file=$HISTORY_FILE" >> "$GITHUB_OUTPUT"' "$HIST_DL"
expect_contains "history download is behind the plan flag" \
  "if: env.TEST_GRAPH_PLAN == 'true'" "$HIST_DL"

expect_contains "plan consumer reads the history step output" \
  'HISTORY_FILE: ${{ steps.history.outputs.file }}' "$PLAN_RUN"
expect_contains "plan consumer guards the history flags on an existing file" \
  'if [ -n "${HISTORY_FILE:-}" ] && [ -f "$HISTORY_FILE" ]' "$PLAN_RUN"
expect_contains "plan consumer passes --history" \
  'HISTORY_ARGS=(--history "$HISTORY_FILE"' "$PLAN_RUN"
expect_contains "plan consumer passes --retention" \
  "--retention 20,30" "$PLAN_RUN"
expect_contains "plan consumer expands the guarded history args" \
  '"${HISTORY_ARGS[@]}"' "$PLAN_RUN"

GUARD_LINE="$(step_line 'Execute execution plan' 'if \[ -n "\$\{HISTORY_FILE:-\}" \]')"
HISTORY_LINE="$(step_line 'Execute execution plan' '\-\-history')"
if [ -n "$GUARD_LINE" ] && [ -n "$HISTORY_LINE" ] && [ "$GUARD_LINE" -lt "$HISTORY_LINE" ]; then
  ok "history flags are conditional, not unconditional"
else
  no "history flags are conditional, not unconditional" \
    "guard at line ${GUARD_LINE:-?}, --history at line ${HISTORY_LINE:-?}"
fi
expect_not_contains "plan generation never receives history flags" \
  "--history" "$PLAN_GEN"

expect_contains "history upload runs even after a failure" \
  "always()" "$HIST_UP"
expect_contains "history upload is gated on a restored file" \
  "steps.history.outputs.file != ''" "$HIST_UP"
expect_contains "history upload republishes the test-history artifact" \
  "name: test-history" "$HIST_UP"
expect_contains "history upload tolerates a missing file" \
  "if-no-files-found: ignore" "$HIST_UP"
expect_contains "history upload never fails the job" \
  "continue-on-error: true" "$HIST_UP"

# ---- (b) step-level timeouts ------------------------------------------------
for STEP in "Generate execution plan" "Execute execution plan" \
            "Download test history" "Upload test history"; do
  BODY="$(step_body "$STEP")"
  if printf '%s\n' "$BODY" | grep -qE '^[[:space:]]+timeout-minutes: [0-9]+$'; then
    ok "step timeout present: $STEP"
  else
    no "step timeout present: $STEP" "no timeout-minutes"
  fi
done
expect_contains "job timeout is still the overall bound" \
  "timeout-minutes: 360" "$YML_TEXT"
JOB_TIMEOUT=360
for STEP in "Generate execution plan" "Execute execution plan" \
            "Download test history" "Upload test history"; do
  STEP_TIMEOUT="$(step_body "$STEP" | grep -E '^[[:space:]]+timeout-minutes: [0-9]+$' \
    | head -1 | awk '{print $2}')"
  if [ -n "$STEP_TIMEOUT" ] && [ "$STEP_TIMEOUT" -le "$JOB_TIMEOUT" ]; then
    ok "step timeout within the job timeout: $STEP ($STEP_TIMEOUT <= $JOB_TIMEOUT)"
  else
    no "step timeout within the job timeout: $STEP" \
      "got '${STEP_TIMEOUT:-none}', job timeout $JOB_TIMEOUT"
  fi
done

# ---- (c) concurrency -------------------------------------------------------
CONCURRENCY="$(awk '/^concurrency:/ { inside = 1 } inside && /^[a-zA-Z]/ && !/^concurrency:/ { exit } inside { print }' "$YML")"
[ -n "$CONCURRENCY" ] && ok "workflow-level concurrency block exists" \
  || no "workflow-level concurrency block exists" "no top-level concurrency:"
expect_contains "concurrency group is keyed by the pull request number" \
  "pull_request.number" "$CONCURRENCY"
expect_contains "concurrency policy is explicit" \
  "cancel-in-progress: false" "$CONCURRENCY"
if awk '/^concurrency:/ { for (i = NR - 8; i < NR; i++) if (i > 0) print i }' "$YML" >/dev/null 2>&1 \
   && grep -B8 '^concurrency:' "$YML" | grep -qE '^#.*(cancel|supersede)'; then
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

# ---- summary ---------------------------------------------------------------
echo
echo "$PASS passed, $FAILN failed"
[ "$FAILN" -eq 0 ]
