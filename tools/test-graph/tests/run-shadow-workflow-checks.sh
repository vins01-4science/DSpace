#!/usr/bin/env bash
# Static contract for the Shadow Validation workflow (MF-20).
#
# The finding: shadow-validation.yml was triggered by the PR event
# (`opened, synchronize, reopened, labeled`) together with test-affected.yml,
# so the replay raced the selective run, found no execution-results artifact
# and ended "not measured" (fail-open) while still spending the monthly budget.
#
# This probe checks the workflow text and its parsed YAML:
#   * the YAML parses;
#   * no pull_request synchronize/opened/reopened trigger is left (the race);
#   * workflow_run names the EXACT Test Affected workflow and fires on
#     `completed`;
#   * no github.event.pull_request reference is left: PR number, head SHA and
#     the upstream run id come from the workflow_run payload, and a fork PR
#     (empty pull_requests) is resolved from the head SHA via the GitHub API;
#   * the artifact names downloaded match the ones Test Affected uploads;
#   * fail-open, the 360-minute timeout, the concurrency group and the
#     pre-start budget count are preserved;
#   * a run that cannot measure does not count as a measured sample: the
#     not-measured path exits 1 without a report, and the budget charges only
#     runs whose replay job actually ran and did not fail.
#
# Usage: bash tools/test-graph/tests/run-shadow-workflow-checks.sh
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
WF="$ROOT/.github/workflows/shadow-validation.yml"
TA="$ROOT/.github/workflows/test-affected.yml"

if ! command -v python3 >/dev/null 2>&1; then
  echo "FAIL: the shadow workflow probe needs python3"
  exit 1
fi
if ! python3 -c 'import yaml' 2>/dev/null; then
  echo "FAIL: the shadow workflow probe needs PyYAML"
  exit 1
fi
if [ ! -f "$WF" ]; then
  echo "FAIL: shadow workflow missing: $WF"
  exit 1
fi
if [ ! -f "$TA" ]; then
  echo "FAIL: Test Affected workflow missing: $TA"
  exit 1
fi

FAIL=0
pass() { echo "PASS: $1"; }
fail() { echo "FAIL: $1"; FAIL=1; }

# The decision body is executed for an unresolved PR: an empty PR number must
# not fall back to 0 and be sampled (0 % 100 < 10 would replay "PR 0").
D="$(mktemp -d)"
trap 'rm -rf "$D"' EXIT
awk '
  /# >>> SHADOW: decision body/ { f=1; next }
  /# <<< SHADOW: decision body/ { exit }
  f { print }
' "$WF" | sed 's/^          //' > "$D/decision.sh"

decide() { # $1=PR number
  : > "$D/out"
  PR_NUMBER="$1" PR_LABELS='' SAMPLE_RATE=10 FORCE_SHADOW=false \
    SHADOW_RUNS_THIS_MONTH=0 SHADOW_MONTHLY_CAP=20 \
    GITHUB_OUTPUT="$D/out" bash "$D/decision.sh" >/dev/null 2>&1
  cat "$D/out"
}
[ "$(decide '')" = "run=false" ] \
  && pass "an unresolved PR is not sampled as PR 0" \
  || fail "an unresolved PR is not sampled as PR 0"
[ "$(decide 105)" = "run=true" ] \
  && pass "a resolved sampled PR still replays" \
  || fail "a resolved sampled PR still replays"

python3 - "$WF" "$TA" <<'PY'
import re
import sys

import yaml

wf_path, ta_path = sys.argv[1], sys.argv[2]
text = open(wf_path, encoding="utf-8").read()
ta_text = open(ta_path, encoding="utf-8").read()
failures = []


def check(cond, label, detail=""):
    if cond:
        print(f"PASS: {label}")
    else:
        print(f"FAIL: {label}" + (f" [{detail}]" if detail else ""))
        failures.append(label)


# --- 1. the YAML parses ------------------------------------------------------
try:
    doc = yaml.safe_load(text)
except Exception as exc:  # noqa: BLE001 - any parse error is the failure
    check(False, "shadow-validation.yml parses as YAML", str(exc))
    sys.exit(1)
check(True, "shadow-validation.yml parses as YAML")

ta = yaml.safe_load(ta_text)
triggers = doc.get("on", doc.get(True)) or {}

# --- 2. trigger: Test Affected completion, not the PR event -----------------
wr = triggers.get("workflow_run") or {}
check(ta.get("name") in (wr.get("workflows") or []),
      f"workflow_run names the exact Test Affected workflow ({ta.get('name')})",
      str(wr.get("workflows")))
check("completed" in (wr.get("types") or []),
      "workflow_run fires when Test Affected completes",
      str(wr.get("types")))

pr = triggers.get("pull_request")
if pr is None:
    check(True, "no racing pull_request trigger")
else:
    types = pr.get("types") if isinstance(pr, dict) else None
    check(bool(types) and set(types) <= {"labeled"},
          "pull_request trigger is limited to the manual labeled path",
          str(pr))

# --- 3. no PR-payload context is left behind --------------------------------
check("github.event.pull_request" not in text,
      "no github.event.pull_request reference is left")
check("github.event.workflow_run.head_sha" in text,
      "head SHA comes from the workflow_run payload")

jobs = doc.get("jobs") or {}
decide = jobs.get("decide") or {}
shadow = jobs.get("shadow") or {}
check({"decide", "shadow"} <= set(jobs),
      "decide and shadow jobs are present", str(list(jobs)))
dsteps = decide.get("steps") or []
steps = shadow.get("steps") or []

ctx = next((s for s in dsteps if s.get("id") == "context"), None)
check(ctx is not None, "decide resolves the PR context in one step")
if ctx:
    env_text = " ".join(str(v) for v in (ctx.get("env") or {}).values())
    run = ctx.get("run") or ""
    check("workflow_run.pull_requests" in env_text,
          "the payload pull_requests list feeds the PR resolution", env_text)
    check("workflow_run.head_sha" in env_text,
          "the payload head SHA feeds the PR resolution", env_text)
    check("commits/" in run and "/pulls" in run,
          "a fork PR (empty pull_requests) resolves its number from the head SHA via the API")

decision = next((s for s in dsteps if s.get("id") == "decision"), None)
check(decision is not None, "the sample decision step is present")
denv = (decision or {}).get("env") or {}
check("steps.context.outputs.pr_number" in str(denv.get("PR_NUMBER", "")),
      "the sample decision gets the PR number from the resolved context",
      str(denv.get("PR_NUMBER")))
check("steps.context.outputs.pr_labels" in str(denv.get("PR_LABELS", "")),
      "the sample decision gets the labels from the resolved context",
      str(denv.get("PR_LABELS")))

checkout = next((s for s in steps
                 if (s.get("uses") or "").startswith("actions/checkout")), None)
check(checkout is not None
      and "needs.decide.outputs.head_sha" in str((checkout.get("with") or {}).get("ref", "")),
      "checkout uses the resolved head SHA",
      str((checkout or {}).get("with")))
check(checkout is not None
      and (checkout.get("with") or {}).get("persist-credentials") is False,
      "checkout does not leave the read-only token in .git/config",
      str((checkout or {}).get("with")))

# --- 4. artifact names match Test Affected -----------------------------------
download = next((s for s in steps
                if s.get("name") == "Download selective plan and results"), None)
check(download is not None, "the selective download step is present")
denv2 = (download or {}).get("env") or {}
drun = (download or {}).get("run") or ""
check("needs.decide.outputs.head_sha" in str(denv2.get("HEAD_SHA", "")),
      "the download targets the resolved head SHA", str(denv2.get("HEAD_SHA")))
check("needs.decide.outputs.run_id" in str(denv2.get("WORKFLOW_RUN_ID", "")),
      "the download targets the completed Test Affected run", str(denv2.get("WORKFLOW_RUN_ID")))
check(re.search(r'\.status == \\?"completed\\?"', drun) is not None,
      "the manual path only reuses a completed Test Affected run")
check("-n execution-results" in drun,
      "the results artifact downloaded is the one Test Affected uploads")
check("-n execution-plan" in drun,
      "the plan artifact downloaded is the one Test Affected uploads")
check(re.search(r"name:\s*execution-results\b", ta_text) is not None,
      "Test Affected still uploads execution-results")

# --- 5. preserved safety properties ------------------------------------------
conc = doc.get("concurrency") or {}
check("shadow-validation" in str(conc.get("group")),
      "the concurrency group is preserved", str(conc))
check(conc.get("cancel-in-progress") is False,
      "concurrency never cancels a running shadow run", str(conc))
check(decide.get("continue-on-error") is True,
      "the decide job stays fail-open")
check(shadow.get("continue-on-error") is True,
      "the replay job stays fail-open")
check(shadow.get("timeout-minutes") == 360,
      "the replay job keeps the 360-minute timeout", str(shadow.get("timeout-minutes")))
full = next((s for s in steps if s.get("name") == "Run full reference suite"), None)
check(full is not None, "the full reference suite step is present")
check((full or {}).get("timeout-minutes") == 360,
      "the full reference suite keeps its 360-minute timeout")
check((full or {}).get("continue-on-error") is True,
      "the full reference suite stays fail-open")
check("available" in str((full or {}).get("if", "")),
      "the full reference suite only runs after the selective artifacts arrived",
      str((full or {}).get("if")))
check(doc.get("permissions") == {"contents": "read", "actions": "read",
                                "pull-requests": "read"},
      "permissions stay read-only (contents/actions/pull-requests)",
      str(doc.get("permissions")))

inline = [s.get("name") for job in jobs.values() for s in (job.get("steps") or [])
          if "${{" in (s.get("run") or "")]
check(not inline, "no ${{ }} expression is inlined into a shell body", ", ".join(inline))

# --- 6. budget counted before start, only for measured runs ------------------
names = [s.get("name") for s in dsteps]
budget = next((s for s in dsteps if s.get("id") == "budget"), None)
check(budget is not None, "the budget step is present")
check("Count shadow runs this month" in names
      and "Decide whether to replay this PR" in names
      and names.index("Count shadow runs this month") < names.index("Decide whether to replay this PR"),
      "the budget is counted before the replay starts")
check("GH_TOKEN" in ((budget or {}).get("env") or {}),
      "the budget step authenticates with the workflow token")
brun = (budget or {}).get("run") or ""
check("actions/artifacts" in brun and "shadow-validation-report" in brun,
      "the budget counts published reports, not decide-only runs")
check("--paginate" in brun,
      "the artifact query follows every page (no undercount past 100 reports)")
check("expired == false" in brun,
      "expired report artifacts are not charged to the budget")

# --- 7. report publication and the not-measured path -------------------------
upload = [s for s in steps if "upload-artifact" in (s.get("uses") or "")]
check(bool(upload), "the report is still published as an artifact")
measured = next((s for s in upload
                 if (s.get("with") or {}).get("name") == "shadow-validation-report"), None)
other = [s for s in upload
         if (s.get("with") or {}).get("name") != "shadow-validation-report"]
check(measured is not None
      and "available == 'true'" in str((measured or {}).get("if")),
      "the counted report artifact is published only for a measured run")
check(bool(other) and "available != 'true'" in str((other[0] or {}).get("if")),
      "a not-measured run uploads its note under a different name")
paths = str(((measured or {}).get("with") or {}).get("path", ""))
check(all(w in paths for w in ("shadow-report.json", "shadow-summary.txt")),
      "the published artifact carries the report and the summary", paths)
retention = ((measured or {}).get("with") or {}).get("retention-days", 0)
check(isinstance(retention, int) and retention >= 31,
      "the counted report artifacts outlive their month", str(retention))
check(denv.get("SAMPLE_RATE") == "10", "the 10% sample rate is preserved",
      str(denv.get("SAMPLE_RATE")))
check(denv.get("SHADOW_MONTHLY_CAP") == "20", "the monthly cap is preserved",
      str(denv.get("SHADOW_MONTHLY_CAP")))
check("steps.budget.outputs.count" in str(denv.get("SHADOW_RUNS_THIS_MONTH", "")),
      "the decision reads the pre-start budget count",
      str(denv.get("SHADOW_RUNS_THIS_MONTH")))
check("github.event.label.name == 'shadow'" in str(decide.get("if") or ""),
      "only the shadow label starts a manual run", str(decide.get("if")))
check(not re.search(r"workflow_run\.conclusion\s*==", text),
      "a failed Test Affected run still triggers the replay (the artifacts decide)")

# --- 8. not-measured path and the report command -----------------------------
not_measured = next((s for s in steps
                     if s.get("name") == "Mark the run as not measured"), None)
check(not_measured is not None and "exit 1" in ((not_measured.get("run") or "")),
      "a run that cannot measure is marked and produces no sample")
report = next((s for s in steps if "ShadowReportCommand" in (s.get("run") or "")), None)
check(report is not None, "the shadow report command is present")
check("needs.decide.outputs.head_sha" in str(((report or {}).get("env") or {}).get("HEAD_SHA", "")),
      "the report records the resolved head SHA")
check('--commit "$HEAD_SHA"' in ((report or {}).get("run") or ""),
      "the report passes the head SHA through the environment")

if failures:
    print(f"FAILED: {len(failures)} shadow workflow check(s)")
    sys.exit(1)
print("PASS: all shadow workflow checks")
PY
python_rc=$?
[ "$python_rc" -eq 0 ] || FAIL=1
exit "$FAIL"
