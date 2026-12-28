#!/usr/bin/env bash
# Local, network-free harness for the round-3/round-4 pipeline fixes.
#
#   F3  affected.sh classifies a changed/added test file by its bare FQCN
#       (NewFeatureTest -> ut.csv, FooIT -> it.csv), not by a stripped package.
#   F5  run.sh reports a missing required jar with a friendly error and exit 1
#       instead of aborting silently under `set -e`.
#   F6  the zero-report backstop extracted from test-affected.yml exits 1 when
#       tests were selected but no surefire/failsafe report exists.
#   S2/S8 the diff used for blast/selection uses --no-renames --diff-filter=ADMRT,
#       so a guarded file renamed out of its prefix or replaced by a symlink is
#       still visible.
#   S5  BLAST_RE (extracted from test-affected.yml) matches the whole build/test
#       surface and does not match docs.
#   S4  the per-named-class assertion fails when a selected class produced no
#       report and passes when it did.
#   S9  affected.sh fails loud when the Java tool exits non-zero without writing
#       stderr (a silent empty affected set must not pass).
#   S12 split-tests.sh fails loud when a class carrying test/suite annotations
#       matches neither surefire nor failsafe includes (coverage would be lost).
#   M6-PROV the diff base follows the index built-from when verifiable (loud
#       fallback to the PR base on a shallow fetch or a diverged lineage), the
#       selection really misses a test changed between built-from and base, and
#       a PR that reverts such a change is still selected by the union of both
#       diffs (neither range alone is a superset).
#   R0  ASM phase-0 reflection safety net is wired end to end: TestGraph.java
#       extracts reflection sites, affected.sh emits a force_full marker, and both
#       workflows fail closed (full reactor) when the marker is present.
#   G7  the R0/R1/R3/S7/S10/S14 probes execute the real logic (compile fixtures and
#       run TestGraph; run the merge-patch decision body; parse the workflow pins)
#       instead of only grepping for wiring strings. Executable parts need javac and
#       the local .m2 runtime jars, and are skipped on a bare CI runner.
#   SQL a changed .sql file forces the full reactor: the real affected.sh (stub
#       index tool) appends a force_full reason for a .sql-only, a mixed
#       .sql+java diff and a case-variant UP.SQL, one line per changed file
#       (two .sql files -> two reasons), leaves the marker absent without .sql,
#       and the workflow's own output block + real force_full arm turn that
#       marker into the full-reactor run.
#
# Usage: tools/test-graph/tests/run-local-checks.sh
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
TG="$ROOT/tools/test-graph"
AFFECTED_YML="$ROOT/.github/workflows/test-affected.yml"
SHADOW_YML="$ROOT/.github/workflows/shadow-validation.yml"

FAIL=0
# Counts suites that were skipped because a fixture tool was unavailable. A
# skip is not a failure, but it must not be reported as a full pass either.
SKIPPED=0
TMPDIRS=()
cleanup() { for d in "${TMPDIRS[@]:-}"; do [ -n "$d" ] && rm -rf "$d"; done; }
trap cleanup EXIT

pass() { echo "PASS: $1"; }
fail() { echo "FAIL: $1"; FAIL=1; }
newtmp() { local d; d="$(mktemp -d)"; TMPDIRS+=("$d"); echo "$d"; }

# Newest non-sources/javadoc jar for a .m2 artifact path, or empty.
find_jar() {
  find "${M2:-$HOME/.m2/repository}/$1" -name '*.jar' \
    ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | sort -V | tail -1
}

# True when the test-graph runtime jars and a JDK javac are available locally, so the
# executable fixture probes can compile and run TestGraph. They are skipped on a bare
# CI runner (tooling-checks.yml installs only a JDK and the static wiring checks run).
tg_runtime_ok() {
  command -v javac >/dev/null 2>&1 || return 1
  local j
  for j in org/jacoco/org.jacoco.core org/ow2/asm/asm org/ow2/asm/asm-tree \
           org/ow2/asm/asm-commons org/xerial/sqlite-jdbc; do
    [ -n "$(find_jar "$j")" ] || return 1
  done
  return 0
}

# ---------------------------------------------------------------------------
# F3 — affected.sh test-file provenance
# ---------------------------------------------------------------------------
f3() {
  local dir stub base head out ut it
  dir="$(newtmp)"
  mkdir -p "$dir/tools/test-graph"
  cp "$TG/affected.sh" "$dir/tools/test-graph/affected.sh"
  # Stub the Java tool: the changed test file must be classified from the diff
  # alone, so the tool contributes nothing.
  cat > "$dir/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
  chmod +x "$dir/tools/test-graph/run.sh"

  (
    cd "$dir" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    mkdir -p dspace-api/src/test/java/org/dspace/impact
    printf 'base\n' > dspace-api/README
    git add -A && git commit -qm base
    base="$(git rev-parse HEAD)"
    printf 'package org.dspace.impact;\npublic class NewFeatureTest {}\n' \
      > dspace-api/src/test/java/org/dspace/impact/NewFeatureTest.java
    printf 'package org.dspace.impact;\npublic class FooIT {}\n' \
      > dspace-api/src/test/java/org/dspace/impact/FooIT.java
    git add -A && git commit -qm add
    head="$(git rev-parse HEAD)"
    bash tools/test-graph/affected.sh --db /dev/null --base "$base" --head "$head" \
      --out "$dir/out" >/dev/null 2>&1
  ) || { fail "F3 affected.sh run crashed"; return; }

  ut="$(cat "$dir/out/ut.csv" 2>/dev/null || true)"
  it="$(cat "$dir/out/it.csv" 2>/dev/null || true)"
  if [ "$ut" = "NewFeatureTest" ] && [ "$it" = "FooIT" ]; then
    pass "F3 NewFeatureTest -> ut.csv, FooIT -> it.csv"
  else
    fail "F3 classification (ut='$ut' it='$it'; want ut=NewFeatureTest it=FooIT)"
  fi
}

# ---------------------------------------------------------------------------
# F5 — run.sh friendly error on a missing ~/.m2
# ---------------------------------------------------------------------------
f5() {
  local dir out rc
  dir="$(newtmp)"
  out="$(M2="$dir/nope" bash "$TG/run.sh" validate --db /dev/null 2>&1)"; rc=$?
  if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q 'ERROR: missing a required jar'; then
    pass "F5 run.sh prints missing-jar error and exits 1"
  else
    fail "F5 run.sh (rc=$rc; out=$out)"
  fi
}

# ---------------------------------------------------------------------------
# F6 — zero-report backstop (extracted from the real workflow)
# ---------------------------------------------------------------------------
extract_backstop() {
  awk '
    /^[[:space:]]*RAN=\$\(find \. -path/ { f=1 }
    f { print }
    f && /^[[:space:]]*fi[[:space:]]*$/ { exit }
  ' "$AFFECTED_YML"
}

f6() {
  local backstop zdir pdir out rc
  backstop="$(extract_backstop)"
  if [ -z "$backstop" ]; then fail "F6 could not extract backstop from workflow"; return; fi

  # negative: UT selected, no reports -> must fail
  zdir="$(newtmp)"
  out="$(cd "$zdir" && UT_CSV=x eval "$backstop" 2>&1)"; rc=$?
  if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q 'NO surefire/failsafe reports'; then
    pass "F6 zero-report backstop fails loud (exit 1)"
  else
    fail "F6 backstop (rc=$rc; out=$out)"
  fi

  # positive: a report exists -> must pass
  pdir="$(newtmp)"
  mkdir -p "$pdir/dspace-api/target/surefire-reports"
  : > "$pdir/dspace-api/target/surefire-reports/TEST-X.xml"
  ( cd "$pdir" && UT_CSV=x eval "$backstop" ) >/dev/null 2>&1; rc=$?
  if [ "$rc" -eq 0 ]; then
    pass "F6 backstop passes when a report exists"
  else
    fail "F6 backstop false-negative (rc=$rc)"
  fi
}

# ---------------------------------------------------------------------------
# S2/S8 — diff must expose renames (both sides) and typechanges
# ---------------------------------------------------------------------------
s2s8() {
  local dir base head new old
  dir="$(newtmp)"
  (
    cd "$dir" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    mkdir -p dspace/config tools
    printf 'cfg\n' > dspace/config/d.cfg
    printf 'tool\n' > tools/x.sh
    git add -A && git commit -qm base
    base="$(git rev-parse HEAD)"
    # rename a guarded file OUT of its prefix + replace a file with a symlink
    git mv dspace/config/d.cfg dspace/moved.cfg
    rm tools/x.sh && ln -s /etc/hostname tools/x.sh
    git add -A && git commit -qm attack
    head="$(git rev-parse HEAD)"
    new="$(git diff --no-renames --name-only --diff-filter=ADMRT "$base...$head")"
    old="$(git diff --name-only --diff-filter=ADMR "$base...$head")"
    printf 'NEW\n%s\nOLD\n%s\n' "$new" "$old"
  ) > "$dir/out" 2>&1 || { fail "S2/S8 diff run crashed"; return; }

  new="$(sed -n '/^NEW$/,/^OLD$/p' "$dir/out" | grep -vE '^(NEW|OLD)$' || true)"
  old="$(sed -n '/^OLD$/,$p' "$dir/out" | grep -v '^OLD$' || true)"
  if printf '%s\n' "$new" | grep -qx 'dspace/config/d.cfg' \
     && printf '%s\n' "$new" | grep -qx 'dspace/moved.cfg' \
     && printf '%s\n' "$new" | grep -qx 'tools/x.sh'; then
    pass "S2/S8 --no-renames+ADMRT exposes rename-old-path and typechange"
  else
    fail "S2/S8 new diff list missing guarded paths: $(printf '%s ' $new)"
  fi
  # Regression guard: the old command hid these (this is what S2/S8 exploited).
  if printf '%s\n' "$old" | grep -qx 'dspace/config/d.cfg' \
     || printf '%s\n' "$old" | grep -qx 'tools/x.sh'; then
    echo "NOTE: S2/S8 old-command no longer hides the attack (flags still safe)"
  fi
}

# ---------------------------------------------------------------------------
# S5 — BLAST_RE covers the build/test surface, not docs
# ---------------------------------------------------------------------------
s5() {
  local re p ok=1
  # G9: single source of truth — extract the shared blast regex from the lib.
  if [ ! -f "$TG/pipeline-lib.sh" ]; then fail "S5 pipeline-lib.sh missing"; return; fi
  re="$(sed -n "s/^BLAST_RE='\(.*\)'$/\1/p" "$TG/pipeline-lib.sh" | head -1)"
  if [ -z "$re" ]; then fail "S5 could not extract BLAST_RE"; return; fi
  for p in src/main/assembly/testEnvironment.xml dspace-test-trace/pom.xml \
           Dockerfile docker-compose.yml checkstyle.xml \
           .github/workflows/test-affected.yml tools/test-graph/run.sh \
           dspace/config/dspace.cfg dspace-api/pom.xml; do
    printf '%s\n' "$p" | grep -qE "$re" || { echo "  S5 NOT matched: $p"; ok=0; }
  done
  for p in README.md docs/guide.adoc; do
    printf '%s\n' "$p" | grep -qE "$re" && { echo "  S5 false match: $p"; ok=0; }
  done
  if [ "$ok" -eq 1 ]; then pass "S5 BLAST_RE covers build/test surface and skips docs"
  else fail "S5 BLAST_RE surface"; fi
}

extract_s4_block() {
  awk '
    /# >>> S4: per-named-class report assertion/ { f=1; next }
    /# <<< S4: per-named-class report assertion/ { exit }
    f { print }
  ' "$AFFECTED_YML"
}

# ---------------------------------------------------------------------------
# S4 — every specifically-named selected class must produce a report
# ---------------------------------------------------------------------------
s4() {
  local block d out rc mut
  block="$(extract_s4_block)"
  if [ -z "$block" ]; then fail "S4 could not extract assertion block"; return; fi

  # negative: selected WantedTest, only an unrelated report exists -> fail
  d="$(newtmp)"
  mkdir -p "$d/dspace-api/target/surefire-reports"
  : > "$d/dspace-api/target/surefire-reports/TEST-org.dspace.OtherTest.xml"
  out="$(cd "$d" && UT_CSV=WantedTest IT_CSV= bash -c "$block" 2>&1)"; rc=$?
  if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q 'NO report'; then
    pass "S4 missing selected class fails loud (exit 1)"
  else
    fail "S4 negative (rc=$rc; out=$out)"
  fi

  # positive: the report names the selected class (as surefire writes it) -> pass
  d="$(newtmp)"
  mkdir -p "$d/dspace-api/target/surefire-reports"
  : > "$d/dspace-api/target/surefire-reports/TEST-org.dspace.impact.WantedTest.xml"
  ( cd "$d" && UT_CSV=WantedTest IT_CSV= bash -c "$block" ) >/dev/null 2>&1; rc=$?
  if [ "$rc" -eq 0 ]; then
    pass "S4 present selected class passes"
  else
    fail "S4 positive (rc=$rc)"
  fi

  # sidecar (ut-fqcn.csv/it-fqcn.csv): exact FQCN match -> pass
  d="$(newtmp)"
  mkdir -p "$d/dspace-api/target/surefire-reports" "$d/target/test-graph/affected"
  : > "$d/dspace-api/target/surefire-reports/TEST-org.dspace.impact.WantedTest.xml"
  printf '%s\n' 'org.dspace.impact.WantedTest' > "$d/target/test-graph/affected/ut-fqcn.csv"
  ( cd "$d" && UT_CSV=WantedTest IT_CSV= bash -c "$block" ) >/dev/null 2>&1; rc=$?
  if [ "$rc" -eq 0 ]; then
    pass "S4 sidecar exact FQCN match passes"
  else
    fail "S4 sidecar exact (rc=$rc)"
  fi

  # sidecar with one missing FQCN -> fail and name the missing FQCN
  d="$(newtmp)"
  mkdir -p "$d/dspace-api/target/surefire-reports" "$d/target/test-graph/affected"
  : > "$d/dspace-api/target/surefire-reports/TEST-org.dspace.impact.ATest.xml"
  printf '%s\n' 'org.dspace.impact.ATest,org.dspace.impact.BTest' > "$d/target/test-graph/affected/ut-fqcn.csv"
  out="$(cd "$d" && UT_CSV=ATest,BTest IT_CSV= bash -c "$block" 2>&1)"; rc=$?
  if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q 'org.dspace.impact.BTest'; then
    pass "S4 sidecar missing FQCN fails and names it"
  else
    fail "S4 sidecar missing (rc=$rc; out=$out)"
  fi

  # decoy: a report with the same SIMPLE name from another package is rejected
  # when the sidecar is present...
  d="$(newtmp)"
  mkdir -p "$d/dspace-api/target/surefire-reports" "$d/target/test-graph/affected"
  : > "$d/dspace-api/target/surefire-reports/TEST-org.dspace.other.WantedTest.xml"
  printf '%s\n' 'org.dspace.impact.WantedTest' > "$d/target/test-graph/affected/ut-fqcn.csv"
  ( cd "$d" && UT_CSV=WantedTest IT_CSV= bash -c "$block" ) >/dev/null 2>&1; rc=$?
  if [ "$rc" -eq 1 ]; then
    pass "S4 sidecar rejects same-simple-name decoy"
  else
    fail "S4 decoy accepted (rc=$rc)"
  fi

  # ...while the same tree WITHOUT the sidecar passes (old simple-name behavior)
  rm -f "$d/target/test-graph/affected/ut-fqcn.csv"
  ( cd "$d" && UT_CSV=WantedTest IT_CSV= bash -c "$block" ) >/dev/null 2>&1; rc=$?
  if [ "$rc" -eq 0 ]; then
    pass "S4 sidecar absent keeps old simple-name behavior"
  else
    fail "S4 no-sidecar fallback (rc=$rc)"
  fi

  # empty sidecar with a non-empty CSV must not weaken the simple-name check
  d="$(newtmp)"
  mkdir -p "$d/dspace-api/target/surefire-reports" "$d/target/test-graph/affected"
  : > "$d/dspace-api/target/surefire-reports/TEST-org.dspace.OtherTest.xml"
  : > "$d/target/test-graph/affected/ut-fqcn.csv"
  ( cd "$d" && UT_CSV=WantedTest IT_CSV= bash -c "$block" ) >/dev/null 2>&1; rc=$?
  if [ "$rc" -eq 1 ]; then
    pass "S4 empty sidecar does not weaken the check"
  else
    fail "S4 empty sidecar (rc=$rc)"
  fi

  # mutation: with fqcn_check removed the decoy is accepted, proving the sidecar
  # probes above depend on the assertion (they would fail if it were deleted)
  mut="$(printf '%s\n' "$block" | awk '
    /fqcn_check\(\) \{/ { skip=1 }
    skip { if ($0 ~ /^[[:space:]]*}[[:space:]]*$/) skip=0; next }
    /fqcn_check target\// { next }
    { print }
  ')"
  if printf '%s\n' "$mut" | grep -q 'fqcn_check'; then
    fail "S4 mutation could not remove fqcn_check"
  else
    d="$(newtmp)"
    mkdir -p "$d/dspace-api/target/surefire-reports" "$d/target/test-graph/affected"
    : > "$d/dspace-api/target/surefire-reports/TEST-org.dspace.other.WantedTest.xml"
    printf '%s\n' 'org.dspace.impact.WantedTest' > "$d/target/test-graph/affected/ut-fqcn.csv"
    ( cd "$d" && UT_CSV=WantedTest IT_CSV= bash -c "$mut" ) >/dev/null 2>&1; rc=$?
    if [ "$rc" -eq 0 ]; then
      pass "S4 mutation: deleting fqcn_check lets the decoy pass"
    else
      fail "S4 mutation probe still rejects the decoy (rc=$rc)"
    fi
  fi
}

# ---------------------------------------------------------------------------
# S10 — merge-patch must not skip (and advance built-from) for a non-doc change
# ---------------------------------------------------------------------------
s10() {
  local y="$ROOT/.github/workflows/merge-patch.yml" n ok=1
  n="$(grep -c 'echo "skip=1"' "$y" 2>/dev/null || true)"
  if ! grep -q 'FALLBACK_MODULES' "$y" || ! grep -q 'INERT_RE' "$y" || [ "$n" -ne 1 ]; then
    fail "S10 merge-patch fallback missing (skip emissions=$n)"; return
  fi

  # Executable: run the real 'Compute affected tests' decision body against a stub
  # affected.sh + a real git repo, and assert the docs-skip / blast / module decisions.
  if ! command -v python3 >/dev/null 2>&1; then
    echo "  S10 executable fixture skipped (python3 absent)"
  else
    local d base rc
    d="$(newtmp)"
    python3 - "$y" "$d/step.sh" <<'PY' || { fail "S10 could not extract the affected step"; return; }
import sys, yaml

with open(sys.argv[1]) as fh:
    doc = yaml.safe_load(fh)
body = None
for s in doc['jobs']['patch']['steps']:
    if s.get('id') == 'affected':
        body = s.get('run')
        break
assert body, 'affected step not found'
body = body.replace('${{ steps.baseline.outputs.db }}', '$DB')
body = body.replace('${{ steps.baseline.outputs.base_sha }}', '$BASE')
body = body.replace('${{ github.sha }}', '$HEAD')
with open(sys.argv[2], 'w') as fh:
    fh.write('set -euo pipefail\n' + body)
PY
    mkdir -p "$d/repo/tools/test-graph"
    cp "$TG/pipeline-lib.sh" "$d/repo/tools/test-graph/pipeline-lib.sh"
    cat > "$d/repo/tools/test-graph/affected.sh" <<'STUB'
#!/usr/bin/env bash
out=target/test-graph/affected
mkdir -p "$out"
printf '%s' "${STUB_UT:-}" > "$out/ut.csv"
printf '%s' "${STUB_IT:-}" > "$out/it.csv"
[ "${STUB_FORCE:-0}" = "1" ] && echo "reflection probe" > "$out/force_full"
exit 0
STUB
    (
      cd "$d/repo" || exit 1
      git init -q .
      git config user.email t@t.t; git config user.name t
      printf '# base\n' > README.md
      mkdir -p dspace-api
      printf '<project/>\n' > dspace-api/pom.xml
      git add -A && git commit -qm base
    ) || { fail "S10 fixture repo init failed"; return; }
    base="$(git -C "$d/repo" rev-parse HEAD)"

    run_case() {
      local name="$1" path="$2" ut="$3" it="$4" force="$5"
      git -C "$d/repo" reset -q --hard "$base" >/dev/null 2>&1
      mkdir -p "$d/repo/$(dirname "$path")"
      printf 'x\n' > "$d/repo/$path"
      git -C "$d/repo" add -A >/dev/null 2>&1
      git -C "$d/repo" commit -qm "$name" >/dev/null 2>&1
      local head; head="$(git -C "$d/repo" rev-parse HEAD)"
      : > "$d/out"
      ( cd "$d/repo" && DB="$d/db.sqlite" BASE="$base" HEAD="$head" \
          GITHUB_OUTPUT="$d/out" STUB_UT="$ut" STUB_IT="$it" STUB_FORCE="$force" \
          bash "$d/step.sh" ) >"$d/$name.log" 2>&1
      echo $?
    }

    # 1) docs-only, index found nothing -> must skip (baseline already current).
    rc="$(run_case docs docs/guide.md "" "" 0)"
    { [ "$rc" -eq 0 ] && grep -q '^skip=1$' "$d/out" && grep -q '^blast=0$' "$d/out"; } \
      || { echo "  S10 docs-only did not skip (rc=$rc):"; sed 's/^/    /' "$d/docs.log"; ok=0; }

    # 2) unclassified non-doc with no known module -> must run the full reactor.
    rc="$(run_case unclassified libfoo/data.sql "" "" 0)"
    { [ "$rc" -eq 0 ] && ! grep -q '^skip=1$' "$d/out" && grep -q '^blast=1$' "$d/out"; } \
      || { echo "  S10 unclassified change skipped (rc=$rc):"; sed 's/^/    /' "$d/unclassified.log"; ok=0; }

    # 3) empty index set but a dspace module changed -> module-suite fallback.
    rc="$(run_case module dspace-api/src/main/java/org/x/New.java "" "" 0)"
    { [ "$rc" -eq 0 ] && ! grep -q '^skip=1$' "$d/out" && grep -q '^modules=dspace-api$' "$d/out"; } \
      || { echo "  S10 module fallback wrong (rc=$rc):"; sed 's/^/    /' "$d/module.log"; ok=0; }

    # 4) index found a UT -> narrowed run, never a skip.
    rc="$(run_case ut dspace-api/src/main/java/org/x/New.java FooTest "" 0)"
    { [ "$rc" -eq 0 ] && ! grep -q '^skip=1$' "$d/out" && grep -q '^ut=FooTest$' "$d/out"; } \
      || { echo "  S10 narrowed UT run wrong (rc=$rc):"; sed 's/^/    /' "$d/ut.log"; ok=0; }

    # 5) reflection marker present -> must force the full reactor, never a skip.
    rc="$(run_case force dspace-api/src/main/java/org/x/New.java "" "" 1)"
    { [ "$rc" -eq 0 ] && ! grep -q '^skip=1$' "$d/out" && grep -q '^blast=1$' "$d/out" \
        && grep -q 'force_full marker' "$d/force.log"; } \
      || { echo "  S10 reflection marker ignored (rc=$rc):"; sed 's/^/    /' "$d/force.log"; ok=0; }
  fi

  if [ "$ok" -eq 1 ]; then pass "S10 merge-patch skip gated (docs skip; blast/module/UT/reflection run)"
  else fail "S10 merge-patch fallback"; fi
}

# ---------------------------------------------------------------------------
# S9 — a tool that exits non-zero with NO stderr must not yield a silent empty set
# ---------------------------------------------------------------------------
s9() {
  local af="$TG/affected.sh" dir base head rc
  dir="$(newtmp)"
  mkdir -p "$dir/tools/test-graph"
  cp "$af" "$dir/tools/test-graph/affected.sh"
  cat > "$dir/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
# Fail loudly on the process exit code but write nothing (no stderr).
exit 1
STUB
  chmod +x "$dir/tools/test-graph/run.sh"
  (
    cd "$dir" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    mkdir -p dspace-api/src/main/java/org/dspace/impact
    printf 'base\n' > dspace-api/README
    git add -A && git commit -qm base
    base="$(git rev-parse HEAD)"
    printf 'package org.dspace.impact;\npublic class Changed {}\n' \
      > dspace-api/src/main/java/org/dspace/impact/Changed.java
    git add -A && git commit -qm add
    head="$(git rev-parse HEAD)"
    bash tools/test-graph/affected.sh --db /dev/null --base "$base" --head "$head" \
      --out "$dir/out" > "$dir/out.log" 2>&1
    echo $? > "$dir/rc"
  ) || { fail "S9 affected.sh run crashed"; return; }
  rc="$(cat "$dir/rc" 2>/dev/null || echo 0)"
  if [ "$rc" -ne 0 ] && grep -q 'refusing to emit' "$dir/out.log"; then
    pass "S9 silent tool failure fails loud (no vacuous empty set)"
  else
    fail "S9 silent tool failure gave rc=$rc (want nonzero + 'refusing to emit')"
  fi
}

# ---------------------------------------------------------------------------
#   AC01 (MF-06) - flag-off compatibility
# Extracts the legacy decision body from test-affected.yml and proves that
#   * it never reads the M6 plan flag/artifact (flag off => nothing changes),
#   * every legacy arm still picks the same full Maven invocation as before,
#   * affected.sh keeps its four-file output contract, and
#   * the four plan steps are the ONLY steps referencing TEST_GRAPH_PLAN
#     (default 'false'): only the upload steps are continue-on-error, the
#     producer and the executor are gated, non-shadowing steps (the executor
#     is the gate and runs after both the producer and the legacy test step).
#   AC02 - the plan step maps index provenance, fallback reasons and modules.
# Network-free: stub `mvn`, local git fixtures only.
# ---------------------------------------------------------------------------
extract_decision_body() {
  awk '
    /# >>> AC01: legacy decision body/ { f=1; next }
    /# <<< AC01: legacy decision body/ { exit }
    f { print }
  ' "$AFFECTED_YML"
}

ac01() {
  local ok=1 body d d2 out rc base head head2 got
  body="$(extract_decision_body)"
  if [ -z "$body" ]; then fail "AC01 could not extract the legacy decision body"; return; fi
  if printf '%s\n' "$body" | grep -qE 'TEST_GRAPH_PLAN|execution-plan|PlanCommand'; then
    echo "  AC01 legacy decision body references the M6 plan"; ok=0
  fi
  printf '%s\n' "$body" | bash -n || { echo "  AC01 decision body is not valid bash"; ok=0; }

  d="$(newtmp)"
  mkdir -p "$d/dspace-api/target" "$d/target/test-graph/affected"
  printf '<project/>\n' > "$d/dspace-api/pom.xml"
  printf 'reflection probe\n' > "$d/target/test-graph/affected/force_full"

  arm() { # $1=baseline $2=force_full $3=ut $4=it $5=changed
    ( cd "$d" || exit 1
      mvn() { printf 'MVN %s\n' "$*"; }
      BASELINE_FOUND="$1" FORCE_FULL="$2" UT_CSV="$3" IT_CSV="$4" CHANGED="$5"
      . "$TG/pipeline-lib.sh"
      eval "$body" )
  }
  expect() { # $1=label $2=fixed text $3=output
    printf '%s\n' "$3" | grep -qF -- "$2" || { echo "  AC01 $1: missing '$2'"; ok=0; }
  }
  expect_line() { # $1=label $2=exact line $3=output
    printf '%s\n' "$3" | grep -qxF -- "$2" || { echo "  AC01 $1: missing exact line '$2'"; ok=0; }
  }
  RETRIES='-Dsurefire.rerunFailingTestsCount=2 -Dfailsafe.rerunFailingTestsCount=2'
  FULL_REACTOR="MVN -B -V install -P-assembly -DskipUnitTests=false -DskipIntegrationTests=false -DfailIfNoTests=false $RETRIES"

  # 1) no baseline -> full suite.
  out="$(arm false false "" "" "dspace-api/pom.xml" 2>&1)"; rc=$?
  expect "no-baseline" "No baseline impact-index found" "$out"
  expect_line "no-baseline" "$FULL_REACTOR" "$out"

  # 2) blast-radius path -> full suite.
  out="$(arm true false "" "" "dspace-api/pom.xml" 2>&1)"
  expect "blast" "High-blast-radius change" "$out"
  expect_line "blast" "$FULL_REACTOR" "$out"

  # 3) reflection marker -> full suite, marker printed.
  out="$(arm true true "" "" "docs/x.md" 2>&1)"
  expect "force-full" "force_full marker" "$out"
  expect "force-full" "reflection probe" "$out"
  expect_line "force-full" "$FULL_REACTOR" "$out"

  # 4) UT + IT -> both filters.
  out="$(arm true false "FooTest" "FooIT" "dspace-api/src/main/java/X.java" 2>&1)"
  expect "ut+it" "Running UT FooTest + IT FooIT" "$out"
  expect_line "ut+it" \
    "MVN -B -V install -P-assembly -DskipUnitTests=false -DfailIfNoTests=false -Dtest=FooTest -DskipIntegrationTests=false -Dit.test=FooIT $RETRIES" \
    "$out"

  # 5) UT only.
  out="$(arm true false "FooTest" "" "dspace-api/src/main/java/X.java" 2>&1)"
  expect "ut" "Running UT FooTest" "$out"
  expect_line "ut" \
    "MVN -B -V install -P-assembly -DskipUnitTests=false -DfailIfNoTests=false -Dtest=FooTest -DskipIntegrationTests=true $RETRIES" \
    "$out"

  # 6) IT only.
  out="$(arm true false "" "FooIT" "dspace-api/src/main/java/X.java" 2>&1)"
  expect "it" "Running IT FooIT" "$out"
  expect_line "it" \
    "MVN -B -V install -P-assembly -DskipIntegrationTests=false -DfailIfNoTests=false -Dit.test=FooIT -DskipUnitTests=true $RETRIES" \
    "$out"

  # 7) docs only -> green exit, no Maven run.
  out="$(arm true false "" "" "docs/x.md" 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] && printf '%s' "$out" | grep -q 'Nothing to test (docs-only change)' \
     && ! printf '%s' "$out" | grep -q '^MVN'; then
    :
  else
    echo "  AC01 docs-only arm wrong (rc=$rc): $out"; ok=0
  fi

  # 8) unclassified non-doc, no module -> full suite.
  out="$(arm true false "" "" "libfoo/data.sql" 2>&1)"
  expect "unclassified" "Unclassified non-doc change" "$out"
  expect_line "unclassified" "$FULL_REACTOR" "$out"

  # 9) touched module with empty selection -> module suites.
  out="$(arm true false "" "" "dspace-api/src/main/java/X.java" 2>&1)"
  expect "module" "Falling back to full suites (UT + IT) of modules: dspace-api" "$out"
  expect_line "module" \
    'MVN -B -V install -P-assembly -DskipUnitTests=true -DskipIntegrationTests=true -DfailIfNoTests=false' \
    "$out"
  expect_line "module" \
    "MVN -B -V install -P-assembly -pl dspace-api -DskipUnitTests=false -DskipIntegrationTests=false -DfailIfNoTests=false $RETRIES" \
    "$out"

  # 10) affected.sh output contract: ut.csv/it.csv/ut-fqcn.csv/it-fqcn.csv.
  d2="$(newtmp)"
  mkdir -p "$d2/tools/test-graph"
  cp "$TG/affected.sh" "$d2/tools/test-graph/affected.sh"
  cat > "$d2/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
  chmod +x "$d2/tools/test-graph/run.sh"
  (
    cd "$d2" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    mkdir -p dspace-api/src/test/java/org/dspace/impact
    printf 'base\n' > dspace-api/README
    git add -A && git commit -qm base
    base="$(git rev-parse HEAD)"
    printf 'package org.dspace.impact;\npublic class NewFeatureTest {}\n' \
      > dspace-api/src/test/java/org/dspace/impact/NewFeatureTest.java
    printf 'package org.dspace.impact;\npublic class FooIT {}\n' \
      > dspace-api/src/test/java/org/dspace/impact/FooIT.java
    git add -A && git commit -qm add
    head="$(git rev-parse HEAD)"
    bash tools/test-graph/affected.sh --db /dev/null --base "$base" --head "$head" \
      --out "$d2/out" >/dev/null 2>&1
    printf 'docs\n' > docs.md
    git add -A && git commit -qm docs
    head2="$(git rev-parse HEAD)"
    bash tools/test-graph/affected.sh --db /dev/null --base "$head" --head "$head2" \
      --out "$d2/out-empty" >/dev/null 2>&1
  ) || { fail "AC01 affected.sh contract fixture crashed"; return; }

  got="$(cat "$d2/out/ut.csv" 2>/dev/null || true)"
  [ "$got" = "NewFeatureTest" ] || { echo "  AC01 ut.csv='$got'"; ok=0; }
  got="$(cat "$d2/out/it.csv" 2>/dev/null || true)"
  [ "$got" = "FooIT" ] || { echo "  AC01 it.csv='$got'"; ok=0; }
  got="$(cat "$d2/out/ut-fqcn.csv" 2>/dev/null || true)"
  [ "$got" = "org.dspace.impact.NewFeatureTest" ] || { echo "  AC01 ut-fqcn.csv='$got'"; ok=0; }
  got="$(cat "$d2/out/it-fqcn.csv" 2>/dev/null || true)"
  [ "$got" = "org.dspace.impact.FooIT" ] || { echo "  AC01 it-fqcn.csv='$got'"; ok=0; }
  for f in ut.csv it.csv ut-fqcn.csv it-fqcn.csv; do
    if [ -f "$d2/out-empty/$f" ] && [ ! -s "$d2/out-empty/$f" ]; then :; else
      echo "  AC01 empty selection: $f missing or non-empty"; ok=0
    fi
  done

  # 11) flag default and gating (also validates the workflow YAML parses).
  # Exactly SIX steps may reference the flag: the plan producer and its upload,
  # the history download and upload, and the plan executor and its upload. A
  # legacy step gated on TEST_GRAPH_PLAN would change which tests run. The
  # executor is the only flagged step that runs tests and the only one that is
  # a real gate: its exact `if` is the plain flag guard (no
  # success()/always()/failure() composition) and it has no continue-on-error,
  # so a legacy failure skips it instead of being masked. continue-on-error is
  # a whitelist: only the pure artifact upload/download steps may carry it -
  # the legacy test step and the plan producer (whose artifact the gated
  # executor consumes) must never be shadow steps.
  if command -v python3 >/dev/null 2>&1; then
    python3 - "$AFFECTED_YML" <<'PY' || { echo "  AC01 flag gating wrong"; ok=0; }
import sys, yaml
doc = yaml.safe_load(open(sys.argv[1]))
job = doc['jobs']['affected-tests']
assert (job.get('env') or {}).get('TEST_GRAPH_PLAN') == "${{ vars.TEST_GRAPH_PLAN || 'false' }}", \
    'flag must default to false via the repository variable'
steps = job['steps']
names = [s.get('name') for s in steps]
def dump(step):
    return yaml.safe_dump(step, sort_keys=True)
flagged = [s for s in steps if 'TEST_GRAPH_PLAN' in dump(s)]
assert len(flagged) == 6, \
    f'expected exactly 6 steps referencing TEST_GRAPH_PLAN, found {[s.get("name") for s in flagged]}'
assert {s['name'] for s in flagged} == {
    'Generate execution plan', 'Upload execution plan',
    'Download test history', 'Execute execution plan',
    'Upload execution results', 'Upload test history'}, \
    [s['name'] for s in flagged]
def step(name):
    return next(s for s in steps if s.get('name') == name)
producer = step('Generate execution plan')
upload_plan = step('Upload execution plan')
download_history = step('Download test history')
legacy = step('Run affected tests')
executor = step('Execute execution plan')
upload_results = step('Upload execution results')
upload_history = step('Upload test history')
# Every flagged step is opt-in: the flag must guard each one.
for s in flagged:
    assert "env.TEST_GRAPH_PLAN == 'true'" in (s.get('if') or ''), \
        f'ungated plan step: {s["name"]}'
# The executor is the gate: its exact `if` is the plain flag guard. No
# success()/always()/failure() composition may let it run with the flag off or
# after a legacy failure, and an expression-valued continue-on-error
# (`${{ true }}`) must not slip past a literal-only check.
assert (executor.get('if') or '').strip() == "env.TEST_GRAPH_PLAN == 'true'", \
    f'executor must be exactly flag-gated: {executor.get("if")!r}'
assert executor.get('continue-on-error') is None, 'executor must be able to fail the gate'
# continue-on-error whitelist: only the pure artifact steps may be shadow.
shadow = {'Upload execution plan', 'Upload execution results',
          'Download test history', 'Upload test history'}
for s in steps:
    if s.get('name') in shadow:
        assert s.get('continue-on-error') is True, \
            f'upload step must not block the run: {s["name"]}'
    else:
        assert s.get('continue-on-error') in (None, False), \
            f'unexpected continue-on-error: {s.get("name")}'
assert legacy.get('continue-on-error') in (None, False), \
    'the legacy test step must decide the gate'
# The executor runs after the producer it consumes and after the legacy step
# it must never mask.
assert names.index('Generate execution plan') < names.index('Execute execution plan')
assert names.index('Run affected tests') < names.index('Execute execution plan')
# The executor is the consumer: it invokes ExecuteCommand on the plan file and
# passes an explicit universe (never the plan selection).
run = executor.get('run') or ''
assert 'org.dspace.testgraph.scheduler.ExecuteCommand' in run, 'executor must invoke ExecuteCommand'
assert '--plan' in run and 'execution-plan.json' in run, 'executor must consume the plan file'
assert '--universe' in run, 'executor must pass the universe explicitly'
for s in flagged:
    if 'always()' in (s.get('if') or ''):
        assert s['name'] in ('Upload execution results', 'Upload test history'), \
            f'unexpected always(): {s["name"]}'
# The producer writes the artifact the executor reads, and the results upload
# publishes both outputs.
assert 'execution-plan.json' in dump(producer)
assert 'execution-plan.json' in str((upload_plan.get('with') or {}).get('path', ''))
paths = str((upload_results.get('with') or {}).get('path', ''))
assert 'execution-results.json' in paths and 'execution-metrics.json' in paths
# History is an optimization: downloaded before the executor, uploaded after
# it, passed as a file path with retention (never as the plan selection), and
# the uploaded directory is the one the consumer writes.
assert names.index('Download test history') < names.index('Execute execution plan')
assert names.index('Execute execution plan') < names.index('Upload test history')
assert '--history' in run and '--retention' in run, \
    'executor must pass the history file and its retention'
assert 'test-history.db' in run, 'executor must pass the persisted history file'
assert str((upload_history.get('with') or {}).get('path', '')) == 'target/test-graph/history', \
    'the uploaded history directory must be the one the consumer writes'
assert str((download_history.get('with') or {}).get('name', '')) == '', \
    'download test history must not declare an upload-style name'
PY
  else
    echo "  AC01 YAML gating probe skipped (python3 absent)"
    grep -qE 'TEST_GRAPH_PLAN: .*vars\.TEST_GRAPH_PLAN.*false' "$AFFECTED_YML" \
      || { echo "  AC01 flag default missing"; ok=0; }
    [ "$(grep -cF "if: env.TEST_GRAPH_PLAN == 'true'" "$AFFECTED_YML")" -eq 4 ] \
      || { echo "  AC01 plan steps are not exactly the four plain flag-gated ones"; ok=0; }
    [ "$(grep -cF "if: always() && env.TEST_GRAPH_PLAN == 'true'" "$AFFECTED_YML")" -eq 2 ] \
      || { echo "  AC01 results/history uploads are not always-uploaded when flagged"; ok=0; }
    [ "$(grep -cF 'continue-on-error: true' "$AFFECTED_YML")" -eq 4 ] \
      || { echo "  AC01 only the artifact steps are continue-on-error"; ok=0; }
    grep -qF 'org.dspace.testgraph.scheduler.ExecuteCommand' "$AFFECTED_YML" \
      || { echo "  AC01 plan executor does not invoke ExecuteCommand"; ok=0; }
    grep -qF -- '--plan "$PLAN_DIR/execution-plan.json"' "$AFFECTED_YML" \
      || { echo "  AC01 plan executor does not consume the plan file"; ok=0; }
    grep -qF -- '--universe "$UNIVERSE"' "$AFFECTED_YML" \
      || { echo "  AC01 plan executor does not pass the universe"; ok=0; }
  fi

  # 12) the scripts this contract lives in stay syntactically valid.
  for s in "$TG/affected.sh" "$TG/run.sh" "$ROOT/tools/test-graph/tests/run-local-checks.sh"; do
    bash -n "$s" || { echo "  AC01 bash -n failed: $s"; ok=0; }
  done

  if [ "$ok" -eq 1 ]; then pass "AC01 flag-off legacy arms and affected.sh contract unchanged"
  else fail "AC01 compatibility"; fi
}

# ---------------------------------------------------------------------------
# TOOLMOD - selected tools/test-graph tests run with the standalone pom
# tools/test-graph is not a module of the root DSpace reactor, so its selected
# tests must be executed via `-f tools/test-graph/pom.xml` for S4 to find the
# reports. Extracts the workflow block and pins mixed sidecars, DSpace-only
# sidecars, and absent sidecars.
# ---------------------------------------------------------------------------
extract_toolmod_body() {
  awk '
    /# >>> TOOLMOD: standalone tooling tests/ { f=1; next }
    /# <<< TOOLMOD: standalone tooling tests/ { exit }
    f { print }
  ' "$AFFECTED_YML"
}
toolmod() {
  local ok=1 body d out rc
  body="$(extract_toolmod_body)"
  if [ -z "$body" ]; then fail "TOOLMOD could not extract block"; return; fi
  printf '%s\n' "$body" | bash -n || { echo "  TOOLMOD block is not valid bash"; ok=0; }

  d="$(newtmp)"
  mkdir -p "$d/target/test-graph/affected"
  local retries='-Dsurefire.rerunFailingTestsCount=2 -Dfailsafe.rerunFailingTestsCount=2'
  run_block() {
    ( cd "$d" || exit 1
      mvn() { printf 'MVN %s\n' "$*"; }
      FLAKY_RETRIES="$retries"
      eval "$body" )
  }

  # Mixed UT/IT sidecars: keep only org.dspace.testgraph.*, sorted and unique.
  printf 'org.dspace.addition.AdditionTest,org.dspace.testgraph.ZTest,org.dspace.testgraph.ATest' \
    > "$d/target/test-graph/affected/ut-fqcn.csv"
  printf 'org.dspace.testgraph.ZTest,org.dspace.testgraph.ITTest\n' \
    > "$d/target/test-graph/affected/it-fqcn.csv"
  out="$(run_block 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] && printf '%s\n' "$out" | grep -qxF \
     "MVN -B -V -f tools/test-graph/pom.xml test -Dtest=org.dspace.testgraph.ATest,org.dspace.testgraph.ITTest,org.dspace.testgraph.ZTest $retries"; then
    :
  else
    echo "  TOOLMOD mixed sidecars wrong (rc=$rc): $out"; ok=0
  fi

  # DSpace-only selection: no standalone tooling Maven run.
  printf 'org.dspace.addition.AdditionTest\n' > "$d/target/test-graph/affected/ut-fqcn.csv"
  : > "$d/target/test-graph/affected/it-fqcn.csv"
  out="$(run_block 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] && ! printf '%s\n' "$out" | grep -q '^MVN'; then
    :
  else
    echo "  TOOLMOD DSpace-only should not invoke tooling mvn (rc=$rc): $out"; ok=0
  fi

  # Missing sidecars: skip cleanly without invoking Maven.
  rm -rf "$d/target"
  out="$(run_block 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] && ! printf '%s\n' "$out" | grep -q '^MVN'; then
    :
  else
    echo "  TOOLMOD missing sidecars wrong (rc=$rc): $out"; ok=0
  fi

  if [ "$ok" -eq 1 ]; then pass "TOOLMOD standalone tools/test-graph tests are executed for S4"
  else fail "TOOLMOD standalone tooling tests"; fi
}

# ---------------------------------------------------------------------------
# SQL - a changed .sql file forces the full reactor
# A migration in one module can break ITs of a module that never appears in the
# diff, so .sql must never ride the touched-module arm. Runs the real
# affected.sh with a stub index tool and pins, for a .sql-only and a mixed
# .sql+java diff, that force_full carries the SQL reason; a java-only diff leaves
# the marker absent. Then feeds the marker through the workflow's real
# force_full arm. Other unclassified files keep their current fallback.
# ---------------------------------------------------------------------------
sqlforce() {
  local af="$TG/affected.sh" d base head rc ok=1 body out out_block ff ff_absent n
  local sql_head java_head mixed_head upper_head two_head
  d="$(newtmp)"
  mkdir -p "$d/tools/test-graph"
  cp "$af" "$d/tools/test-graph/affected.sh"
  cat > "$d/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "${STUB_LOG:-/dev/null}"
exit 0
STUB
  chmod +x "$d/tools/test-graph/run.sh"
  : > "$d/db.sqlite"
  (
    cd "$d" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    mkdir -p dspace-api/src/main/java/org/dspace/impact \
             dspace-api/src/main/resources/org/dspace/storage/rdbms/sql
    printf 'base\n' > dspace-api/README
    git add -A && git commit -qm base
    printf 'ALTER TABLE x ADD y INT;\n' \
      > dspace-api/src/main/resources/org/dspace/storage/rdbms/sql/migration.sql
    git add -A && git commit -qm sql
    printf 'package org.dspace.impact;\npublic class Changed {}\n' \
      > dspace-api/src/main/java/org/dspace/impact/Changed.java
    git add -A && git commit -qm java
    printf 'ALTER TABLE x ADD z INT;\n' \
      >> dspace-api/src/main/resources/org/dspace/storage/rdbms/sql/migration.sql
    printf 'package org.dspace.impact;\npublic class Changed { int z; }\n' \
      > dspace-api/src/main/java/org/dspace/impact/Changed.java
    git add -A && git commit -qm mixed
    printf 'ALTER TABLE x ADD w INT;\n' \
      > dspace-api/src/main/resources/org/dspace/storage/rdbms/sql/UP.SQL
    git add -A && git commit -qm upper
    printf 'ALTER TABLE x ADD a INT;\n' \
      > dspace-api/src/main/resources/org/dspace/storage/rdbms/sql/002-a.sql
    printf 'ALTER TABLE x ADD b INT;\n' \
      > dspace-api/src/main/resources/org/dspace/storage/rdbms/sql/003-b.sql
    git add -A && git commit -qm two
  ) || { fail "SQL force_full fixture repo init failed"; return; }

  base="$(git -C "$d" rev-parse HEAD~5)"
  sql_head="$(git -C "$d" rev-parse HEAD~4)"
  java_head="$(git -C "$d" rev-parse HEAD~3)"
  mixed_head="$(git -C "$d" rev-parse HEAD~2)"
  upper_head="$(git -C "$d" rev-parse HEAD~1)"
  two_head="$(git -C "$d" rev-parse HEAD)"

  run_affected() { # $1=label $2=base $3=head
    ( cd "$d" && STUB_LOG="$d/stub-$1.log" bash tools/test-graph/affected.sh \
        --db "$d/db.sqlite" --base "$2" --head "$3" --out "$d/out-$1" ) \
      >"$d/$1.log" 2>&1
  }

  # (a) .sql-only diff: the marker must carry the reason, and .sql must not be
  # routed into any lookup arm (there is nothing else in the diff).
  run_affected sql-only "$base" "$sql_head"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "  SQL .sql-only affected.sh failed (rc=$rc):"; sed 's/^/    /' "$d/sql-only.log"; ok=0
  else
    if ! grep -q 'sql' "$d/out-sql-only/force_full" 2>/dev/null; then
      echo "  SQL .sql-only did not append a force_full reason"; ok=0
    elif ! grep -qF 'migration.sql' "$d/out-sql-only/force_full"; then
      echo "  SQL .sql-only reason does not name the changed file"; ok=0
    fi
    if [ -s "$d/stub-sql-only.log" ]; then
      echo "  SQL .sql-only was routed into a lookup arm: $(cat "$d/stub-sql-only.log")"; ok=0
    fi
  fi

  # (a2) case-variant UP.SQL is a migration too: a case-sensitive glob would
  # leave the marker absent and let it ride the touched-module fallback.
  run_affected upper "$mixed_head" "$upper_head"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "  SQL UP.SQL affected.sh failed (rc=$rc):"; sed 's/^/    /' "$d/upper.log"; ok=0
  else
    grep -qF 'UP.SQL' "$d/out-upper/force_full" 2>/dev/null \
      || { echo "  SQL UP.SQL did not append a force_full reason"; ok=0; }
    if [ -s "$d/stub-upper.log" ]; then
      echo "  SQL UP.SQL was routed into a lookup arm: $(cat "$d/stub-upper.log")"; ok=0
    fi
  fi

  # (a3) the marker is append-only: two changed .sql files must leave TWO reason
  # lines (a single `>` would keep only the last one).
  run_affected two "$upper_head" "$two_head"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "  SQL two-.sql affected.sh failed (rc=$rc):"; sed 's/^/    /' "$d/two.log"; ok=0
  else
    n="$(grep -c 'sql migration changed' "$d/out-two/force_full" 2>/dev/null || true)"
    [ "${n:-0}" -eq 2 ] \
      || { echo "  SQL two .sql files produced ${n:-0} reason line(s), want 2"; ok=0; }
    for f in 002-a.sql 003-b.sql; do
      grep -qF "$f" "$d/out-two/force_full" 2>/dev/null \
        || { echo "  SQL two .sql reasons missing $f"; ok=0; }
    done
  fi

  # (b) mixed .sql + .java diff: the marker still carries the SQL reason, and the
  # .sql path never reaches the index tool.
  run_affected mixed "$java_head" "$mixed_head"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "  SQL mixed affected.sh failed (rc=$rc):"; sed 's/^/    /' "$d/mixed.log"; ok=0
  else
    if ! grep -q 'sql' "$d/out-mixed/force_full" 2>/dev/null \
       || ! grep -qF 'migration.sql' "$d/out-mixed/force_full"; then
      echo "  SQL mixed diff did not append the SQL force_full reason"; ok=0
    fi
    if grep -q 'migration.sql' "$d/stub-mixed.log" 2>/dev/null; then
      echo "  SQL mixed diff routed the .sql file into a lookup arm"; ok=0
    fi
  fi

  # (c) control: a .java-only diff leaves the marker absent.
  run_affected java-only "$sql_head" "$java_head"; rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "  SQL java-only affected.sh failed (rc=$rc):"; sed 's/^/    /' "$d/java-only.log"; ok=0
  elif [ -e "$d/out-java-only/force_full" ]; then
    echo "  SQL java-only diff wrote force_full: $(cat "$d/out-java-only/force_full")"; ok=0
  fi

  # (d) the workflow's real force_full consumer still turns the SQL marker into
  # the full-reactor arm (same extraction the AC01 probe uses). FORCE_FULL is
  # derived by executing the affected step's own GITHUB_OUTPUT block against the
  # marker, not hardcoded here: a flipped true/false must fail this probe.
  body="$(extract_decision_body)"
  out_block="$(awk '
    /echo "ut_csv<<EOF"/ { f=1; print "{"; print; next }
    f && /^[[:space:]]*\} >> "\$GITHUB_OUTPUT"/ { print; exit }
    f
  ' "$AFFECTED_YML")"
  if [ ! -s "$d/out-sql-only/force_full" ]; then
    echo "  SQL consumer: no marker from the .sql-only run to feed the arm"; ok=0
  elif [ -z "$body" ]; then
    echo "  SQL consumer: could not extract the legacy decision body"; ok=0
  elif [ -z "$out_block" ]; then
    echo "  SQL consumer: could not extract the affected step's output block"; ok=0
  else
    mkdir -p "$d/consumer/target/test-graph/affected" "$d/consumer/dspace-api/target"
    cp "$d/out-sql-only/force_full" "$d/consumer/target/test-graph/affected/force_full"
    derive() { # $1=GITHUB_OUTPUT file -> the force_full value the workflow emits
      ( cd "$d/consumer" && GITHUB_OUTPUT="$1" UT_CSV='' IT_CSV='' DB="$d/db.sqlite" \
          bash -c "$out_block" ) >/dev/null 2>&1
      sed -n 's/^force_full=//p' "$1" 2>/dev/null
    }
    ff="$(derive "$d/consumer/ff-with")"
    rm -f "$d/consumer/target/test-graph/affected/force_full"
    ff_absent="$(derive "$d/consumer/ff-without")"
    cp "$d/out-sql-only/force_full" "$d/consumer/target/test-graph/affected/force_full"
    [ "$ff" = "true" ] \
      || { echo "  SQL consumer: output block did not emit force_full=true from the marker (got '$ff')"; ok=0; }
    [ "$ff_absent" = "false" ] \
      || { echo "  SQL consumer: output block emitted force_full='$ff_absent' without a marker"; ok=0; }
    {
      echo 'mvn() { printf "MVN %s\n" "$*"; }'
      echo "BASELINE_FOUND=true FORCE_FULL=$ff UT_CSV='' IT_CSV=''"
      echo "CHANGED='dspace-api/src/main/resources/org/dspace/storage/rdbms/sql/migration.sql'"
      echo ". '$TG/pipeline-lib.sh'"
      printf '%s\n' "$body"
    } > "$d/consumer/arm.sh"
    out="$( cd "$d/consumer" && bash arm.sh 2>&1 )"
    printf '%s\n' "$out" | grep -qF 'FULL reactor suite' \
      || { echo "  SQL consumer: force_full did not select the full-reactor arm"; ok=0; }
    printf '%s\n' "$out" | grep -qF 'migration.sql' \
      || { echo "  SQL consumer: the SQL marker reason was not printed"; ok=0; }
    printf '%s\n' "$out" | grep -qxF 'MVN -B -V install -P-assembly -DskipUnitTests=false -DskipIntegrationTests=false -DfailIfNoTests=false -Dsurefire.rerunFailingTestsCount=2 -Dfailsafe.rerunFailingTestsCount=2' \
      || { echo "  SQL consumer: full-reactor Maven line missing"; ok=0; }
  fi

  if [ "$ok" -eq 1 ]; then pass "SQL .sql forces the full reactor (marker + workflow arm)"
  else fail "SQL .sql force_full"; fi
}

# ---------------------------------------------------------------------------
# AC02 - plan step provenance, fallback mapping and module attribution
# Extracts the "Generate execution plan" body from test-affected.yml and runs it
# in a git fixture with stub mvn/java/sqlite3. Pins:
#   * index_version comes from meta.content_hash, not the artifact file hash
#     (with a documented file-hash fallback for a legacy index, and a no-index
#     sentinel that is not the empty-file hash);
#   * fallbackReason mirrors the legacy gate (baseline / blast / force_full);
#   * nested module paths stay whole and sidecar tokens are trimmed.
# ---------------------------------------------------------------------------
extract_plan_body() {
  awk '
    /# >>> AC02: plan step body/ { f=1; next }
    /# <<< AC02: plan step body/ { exit }
    f { print }
  ' "$AFFECTED_YML" | sed 's/^          //'
}

ac02() {
  local ok=1 body d base norm blast got want
  body="$(extract_plan_body)"
  if [ -z "$body" ]; then fail "AC02 could not extract the plan step body"; return; fi
  # GitHub expressions are not bash: the fixture supplies the two SHAs.
  body="$(printf '%s\n' "$body" \
    | sed -e 's/^BASE_SHA=.*/BASE_SHA="$FIX_BASE"/' \
          -e 's/^HEAD_SHA=.*/HEAD_SHA="$FIX_HEAD"/')"
  printf '%s\n' "$body" | bash -n \
    || { echo "  AC02 plan body is not valid bash"; ok=0; }

  d="$(newtmp)"
  mkdir -p "$d/bin" "$d/tools/test-graph" "$d/dspace-api" \
           "$d/dspace/modules/additions/src/test/java/org/dspace/addition" \
           "$d/tools/test-graph/src/test/java/org/dspace/testgraph"
  cp "$TG/pipeline-lib.sh" "$d/tools/test-graph/pipeline-lib.sh"
  printf '<project/>\n' > "$d/dspace-api/pom.xml"
  printf '<project/>\n' > "$d/dspace/modules/additions/pom.xml"
  printf '<project/>\n' > "$d/tools/test-graph/pom.xml"
  printf 'package org.dspace.addition;\npublic class AdditionTest {}\n' \
    > "$d/dspace/modules/additions/src/test/java/org/dspace/addition/AdditionTest.java"
  printf 'package org.dspace.testgraph;\npublic class ToolTest {}\n' \
    > "$d/tools/test-graph/src/test/java/org/dspace/testgraph/ToolTest.java"
  : > "$d/index.sqlite"

  cat > "$d/bin/mvn" <<'STUB'
#!/usr/bin/env bash
printf 'MVN %s\n' "$*" >> "$FIX_LOG"
for a in "$@"; do
  case "$a" in -Dmdep.outputFile=*) : > "${a#-Dmdep.outputFile=}" ;; esac
done
exit 0
STUB
  cat > "$d/bin/java" <<'STUB'
#!/usr/bin/env bash
printf 'JAVA %s\n' "$*" >> "$FIX_LOG"
prev=""
for a in "$@"; do
  if [ "$prev" = "--out" ]; then mkdir -p "$(dirname "$a")"; printf '{}\n' > "$a"; fi
  prev="$a"
done
exit 0
STUB
  cat > "$d/bin/sqlite3" <<'STUB'
#!/usr/bin/env bash
[ "${SQLITE_MODE:-hash}" = "legacy" ] && exit 1
echo '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
STUB
  chmod +x "$d/bin/mvn" "$d/bin/java" "$d/bin/sqlite3"

  (
    cd "$d" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    printf 'base\n' > README
    git add -A && git commit -qm base
  ) || { fail "AC02 git fixture crashed"; return; }
  base="$(git -C "$d" rev-parse HEAD)"
  (
    cd "$d" || exit 1
    mkdir -p dspace-api/src/main/java
    printf 'class X {}\n' > dspace-api/src/main/java/X.java
    git add -A && git commit -qm change
  )
  norm="$(git -C "$d" rev-parse HEAD)"
  (
    cd "$d" || exit 1
    printf '<project/>\n' > pom.xml
    git add -A && git commit -qm blast
  )
  blast="$(git -C "$d" rev-parse HEAD)"

  run_plan() { # $1=base $2=head $3=baseline_found $4=force_full $5=db $6=sqlite_mode
    (
      cd "$d" || exit 1
      rm -rf target
      mkdir -p target/test-graph/affected
      # A stray leading space and a CRLF-style CR: both must be trimmed before
      # the module lookup and the PlanCommand selection.
      printf ' org.dspace.addition.AdditionTest\r,org.dspace.testgraph.ToolTest' \
        > target/test-graph/affected/ut-fqcn.csv
      : > target/test-graph/affected/it-fqcn.csv
      [ "$4" = "true" ] && printf 'reflection probe\n' > target/test-graph/affected/force_full
      : > "$d/plan.log"
      FIX_LOG="$d/plan.log" FIX_BASE="$1" FIX_HEAD="$2" BASELINE_FOUND="$3" \
        FORCE_FULL="$4" DB="$5" SQLITE_MODE="$6" PATH="$d/bin:$PATH" \
        bash -c "$body" > "$d/plan.out" 2>&1
    )
  }
  plan_field() { # $1=option $2=log
    grep '^JAVA ' "$2" | tail -1 | sed -n "s/.* $1 \([^ ]*\).*/\1/p"
  }
  plan_selections() { # $1=log
    grep '^JAVA ' "$1" | tail -1 | grep -o -- '--selection [^ ]*' \
      | sed 's/^--selection //' | sort
  }

  # A) content hash, no fallback, nested module paths, trimmed sidecar tokens.
  run_plan "$base" "$norm" true false "$d/index.sqlite" hash \
    || { echo "  AC02 normal run failed"; sed 's/^/    /' "$d/plan.out"; ok=0; }
  got="$(plan_field --index-version "$d/plan.log")"
  [ "$got" = "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" ] \
    || { echo "  AC02 index-version='$got' (want meta.content_hash)"; ok=0; }
  got="$(plan_field --fallback "$d/plan.log")"
  [ "$got" = "NONE" ] || { echo "  AC02 normal fallback='$got'"; ok=0; }
  got="$(plan_selections "$d/plan.log" | paste -sd'|' -)"
  [ "$got" = "dspace/modules/additions:org.dspace.addition.AdditionTest:-|tools/test-graph:org.dspace.testgraph.ToolTest:-" ] \
    || { echo "  AC02 selections='$got'"; ok=0; }

  # B) force_full marker -> GRAPH_UNAVAILABLE even when candidates exist.
  run_plan "$base" "$norm" true true "$d/index.sqlite" hash
  got="$(plan_field --fallback "$d/plan.log")"
  [ "$got" = "GRAPH_UNAVAILABLE" ] || { echo "  AC02 force_full fallback='$got'"; ok=0; }

  # C) blast-radius wins over force_full, exactly like the legacy gate order.
  run_plan "$base" "$blast" true true "$d/index.sqlite" hash
  got="$(plan_field --fallback "$d/plan.log")"
  [ "$got" = "GLOBAL_CONFIG_CHANGED" ] || { echo "  AC02 blast fallback='$got'"; ok=0; }

  # D) no baseline -> GRAPH_UNAVAILABLE and a named sentinel, not the hash of
  #    any empty file (e3b0c442...).
  run_plan "$base" "$norm" false false "" hash
  got="$(plan_field --fallback "$d/plan.log")"
  [ "$got" = "GRAPH_UNAVAILABLE" ] || { echo "  AC02 no-baseline fallback='$got'"; ok=0; }
  want="sha256:$(printf 'no-index' | sha256sum | cut -d' ' -f1)"
  got="$(plan_field --index-version "$d/plan.log")"
  [ "$got" = "$want" ] || { echo "  AC02 no-baseline index-version='$got' (want '$want')"; ok=0; }
  [ "$got" != "sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" ] \
    || { echo "  AC02 no-baseline sentinel is the empty-file hash"; ok=0; }

  # E) legacy index without meta.content_hash -> documented artifact-file hash.
  printf 'legacy-index\n' > "$d/legacy.sqlite"
  run_plan "$base" "$norm" true false "$d/legacy.sqlite" legacy
  want="sha256:$(sha256sum "$d/legacy.sqlite" | cut -d' ' -f1)"
  got="$(plan_field --index-version "$d/plan.log")"
  [ "$got" = "$want" ] || { echo "  AC02 legacy index-version='$got' (want '$want')"; ok=0; }
  grep -qF 'artifact-file hash' "$d/plan.out" \
    || { echo "  AC02 legacy file-hash fallback is not documented in the log"; ok=0; }

  if [ "$ok" -eq 1 ]; then pass "AC02 plan step provenance, fallback mapping and module attribution"
  else fail "AC02 plan step"; fi
}

# ---------------------------------------------------------------------------
# M6-PROV - the diff base follows the index built-from (MF-16) and its guards
# Extracts the M6-PROV decision block from test-affected.yml and executes it
# with a stub git, then runs the real affected.sh selection:
#   * a verifiable built-from (40-hex, ancestor of HEAD and of the PR base) is
#     the diff base, so changes merged into the base after the index build are
#     still analyzed;
#   * an unresolvable built-from (shallow fetch / missing object) falls back
#     loudly, never to a silent empty selection;
#   * a built-from that diverged from the PR base is refused loudly (it could
#     under-select) while the index stays usable from the PR base;
#   * a PR base that cannot be resolved is reported as unverifiable, never
#     misreported as a divergence (git exits 128, not 1);
#   * a PR that REVERTS a commit landed between built-from and base is still
#     selected: built-from...head is empty there, so the gate must union both
#     diffs instead of replacing one with the other;
#   * one trailing LF is normalized, embedded line breaks are rejected.
# ---------------------------------------------------------------------------
extract_prov_body() {
  awk '
    /# >>> M6-PROV: / { f=1; next }
    /# <<< M6-PROV/ { exit }
    f { print }
  ' "$AFFECTED_YML"
}

m6prov() {
  local ok=1 body d out db diff bf base fd head
  body="$(extract_prov_body)"
  if [ -z "$body" ]; then fail "M6-PROV could not extract the provenance decision body"; return; fi
  printf '%s\n' "$body" | bash -n || { echo "  M6-PROV decision body is not valid bash"; ok=0; }

  d="$(newtmp)"; mkdir -p "$d/bin"
  # The block only runs `git merge-base --is-ancestor <ancestor> <descendant>`:
  # the ancestor can be missing (shallow fetch) or simply not an ancestor of the
  # given descendant (diverged lineage), and the descendant (PR base) can itself
  # be missing - which git reports with 128, not 1.
  cat > "$d/bin/git" <<'STUB'
#!/usr/bin/env bash
if [ "$1" = merge-base ] && [ "$2" = --is-ancestor ]; then
  [ "$3" = "${STUB_MISSING:-}" ] && exit 128
  [ "$4" = "${STUB_MISSING_BASE:-}" ] && exit 128
  [ "$4" = "${STUB_DIVERGED:-}" ] && exit 1
  exit 0
fi
exit 0
STUB
  chmod +x "$d/bin/git"
  bf=1111111111111111111111111111111111111111
  base=2222222222222222222222222222222222222222
  run_prov() { # $1=BUILT_FROM $2=missing object $3=diverged from $4=missing PR base
    : > "$d/github-output"
    (
      cd "$d" || exit 1
      GITHUB_OUTPUT="$d/github-output" BUILT_FROM="$1" PR_BASE_SHA="$base" RUN_ID=777 \
        STUB_MISSING="$2" STUB_DIVERGED="$3" STUB_MISSING_BASE="${4:-}" PATH="$d/bin:$PATH" \
        bash -c "$body" > "$d/prov.out" 2>&1
    )
    out="$(cat "$d/prov.out")"
    db="$(sed -n 's/^db=//p' "$d/github-output")"
    diff="$(sed -n 's/^diff_base=//p' "$d/github-output")"
  }

  # 1) valid built-from -> used as the diff base, index kept.
  run_prov "$bf" "" ""
  [ "$db" = "./idx/root-index.sqlite" ] || { echo "  M6-PROV valid: db='$db'"; ok=0; }
  [ "$diff" = "$bf" ] || { echo "  M6-PROV valid: diff_base='$diff' (want built-from)"; ok=0; }
  grep -qF "Diff base: index built-from $bf" <<< "$out" \
    || { echo "  M6-PROV valid: diff-base choice is not logged"; ok=0; }

  # 2) unresolvable built-from (shallow fetch) -> no baseline, loud fallback.
  run_prov "$bf" "$bf" ""
  [ -z "$db" ] || { echo "  M6-PROV unresolvable: db='$db' (want empty -> full suite)"; ok=0; }
  [ -z "$diff" ] || { echo "  M6-PROV unresolvable: diff_base='$diff' (want empty -> PR base)"; ok=0; }
  grep -q 'unverifiable provenance' <<< "$out" \
    || { echo "  M6-PROV unresolvable: fallback is not loud"; ok=0; }

  # 3) diverged lineage: still an ancestor of HEAD, not of the PR base -> the
  #    index stays usable but the diff base must be the PR base, loudly.
  run_prov "$bf" "" "$base"
  [ "$db" = "./idx/root-index.sqlite" ] || { echo "  M6-PROV diverged: db='$db'"; ok=0; }
  [ -z "$diff" ] || { echo "  M6-PROV diverged: diff_base='$diff' (want empty -> PR base)"; ok=0; }
  grep -q 'not an ancestor of the PR base' <<< "$out" \
    || { echo "  M6-PROV diverged: divergence is not logged"; ok=0; }

  # 3b) the PR base object is missing (shallow fetch / bad revision): git exits
  #     128. That is "cannot verify", never a divergence - keep the index but
  #     diff from the PR base only and say why.
  run_prov "$bf" "" "" "$base"
  [ "$db" = "./idx/root-index.sqlite" ] || { echo "  M6-PROV missing-base: db='$db'"; ok=0; }
  [ -z "$diff" ] || { echo "  M6-PROV missing-base: diff_base='$diff' (want empty -> PR base)"; ok=0; }
  grep -q 'cannot verify' <<< "$out" \
    || { echo "  M6-PROV missing-base: exit 128 is not reported as unverifiable"; ok=0; }
  grep -q 'diverged baseline lineage' <<< "$out" \
    && { echo "  M6-PROV missing-base: exit 128 was misreported as a divergence"; ok=0; }

  # 4) exactly one trailing LF is normalized; an embedded line break is a
  #    malformed artifact and stays rejected (never a synthetic SHA).
  run_prov "$bf"$'\n' "" ""
  [ "$diff" = "$bf" ] || { echo "  M6-PROV trailing-LF: diff_base='$diff'"; ok=0; }
  run_prov "$bf"$'\n'"$base" "" ""
  [ -z "$db" ] && [ -z "$diff" ] || { echo "  M6-PROV embedded-LF: db='$db' diff_base='$diff'"; ok=0; }

  # 5) non-hex / short value -> no baseline.
  run_prov deadbeef "" ""
  [ -z "$db" ] && [ -z "$diff" ] || { echo "  M6-PROV bad-shape: db='$db' diff_base='$diff'"; ok=0; }

  # 6) the decision is consumed by every diff site: both CHANGED/blast diffs
  #    are the UNION of the effective base and the PR base, affected.sh gets
  #    both bases, every --base argument is quoted, and no diff starts from a
  #    single raw base.
  [ "$(grep -cF 'DIFF_BASE="${DIFF_BASE:-$BASE_SHA}"' "$AFFECTED_YML")" -eq 3 ] \
    || { echo "  M6-PROV not all three diff sites honor the effective base"; ok=0; }
  [ "$(grep -cF 'diff_union_files "$HEAD_SHA" "$DIFF_BASE" "$BASE_SHA"' "$AFFECTED_YML")" -eq 2 ] \
    || { echo "  M6-PROV the CHANGED/blast diffs are not the union of both bases"; ok=0; }
  [ "$(grep -cF '"$BASE_SHA...$HEAD_SHA"' "$AFFECTED_YML")" -eq 0 ] \
    || { echo "  M6-PROV a diff still starts from a single raw base"; ok=0; }
  [ "$(grep -cF -- '--base "$DIFF_BASE"' "$AFFECTED_YML")" -eq 1 ] \
    || { echo "  M6-PROV affected.sh does not receive the effective base exactly once"; ok=0; }
  [ "$(grep -cF -- '--union-base "$BASE_SHA"' "$AFFECTED_YML")" -eq 1 ] \
    || { echo "  M6-PROV affected.sh does not receive the PR base as the union base"; ok=0; }
  [ "$(grep -cE -- '--(union-)?base[[:space:]]+\$' "$AFFECTED_YML")" -eq 0 ] \
    || { echo "  M6-PROV an unquoted --base/\$VAR reaches a shell word"; ok=0; }

  # 7) executable: a test changed between the index build and the PR base is
  #    MISSED by the PR-base diff and CAUGHT by the built-from diff - exactly
  #    the under-selection MF-16 describes.
  fd="$(newtmp)"
  mkdir -p "$fd/tools/test-graph" "$fd/dspace-api/src/main/java/org/dspace/impact" \
           "$fd/dspace-api/src/test/java/org/dspace/impact"
  cp "$TG/affected.sh" "$fd/tools/test-graph/affected.sh"
  cat > "$fd/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
  chmod +x "$fd/tools/test-graph/run.sh"
  (
    cd "$fd" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    printf 'package org.dspace.impact;\npublic class FooTest {}\n' \
      > dspace-api/src/test/java/org/dspace/impact/FooTest.java
    printf 'package org.dspace.impact;\npublic class A {}\n' \
      > dspace-api/src/main/java/org/dspace/impact/A.java
    git add -A && git commit -qm 'index build'
    printf 'package org.dspace.impact;\npublic class FooTest { int x; }\n' \
      > dspace-api/src/test/java/org/dspace/impact/FooTest.java
    git add -A && git commit -qm 'base: test changed after the index build'
    printf 'package org.dspace.impact;\npublic class A { int y; }\n' \
      > dspace-api/src/main/java/org/dspace/impact/A.java
    git add -A && git commit -qm 'pr: main class changed'
  ) || { fail "M6-PROV selection fixture crashed"; return; }
  bf="$(git -C "$fd" rev-parse HEAD~2)"
  base="$(git -C "$fd" rev-parse HEAD~1)"
  head="$(git -C "$fd" rev-parse HEAD)"
  ( cd "$fd" && bash tools/test-graph/affected.sh --db /dev/null --base "$base" --head "$head" \
      --out "$fd/out-base" ) >/dev/null 2>&1
  ( cd "$fd" && bash tools/test-graph/affected.sh --db /dev/null --base "$bf" --head "$head" \
      --out "$fd/out-bf" ) >/dev/null 2>&1
  [ -f "$fd/out-base/ut.csv" ] || { echo "  M6-PROV PR-base selection produced no ut.csv"; ok=0; }
  [ -f "$fd/out-bf/ut.csv" ] || { echo "  M6-PROV built-from selection produced no ut.csv"; ok=0; }
  if [ -s "$fd/out-base/ut.csv" ]; then
    echo "  M6-PROV PR-base diff unexpectedly selected $(cat "$fd/out-base/ut.csv")"; ok=0
  fi
  grep -qxF FooTest "$fd/out-bf/ut.csv" 2>/dev/null \
    || { echo "  M6-PROV built-from diff missed the test changed after the index build"; ok=0; }

  # 8) executable: the PR REVERTS a commit landed between the index build and
  #    the PR base. built-from...head is then EMPTY while base...head lists the
  #    file, so diffing from built-from alone silently selects nothing. The
  #    union of both ranges must still select the reverted test.
  fd="$(newtmp)"
  mkdir -p "$fd/tools/test-graph" "$fd/dspace-api/src/test/java/org/dspace/impact"
  cp "$TG/affected.sh" "$fd/tools/test-graph/affected.sh"
  cat > "$fd/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
  chmod +x "$fd/tools/test-graph/run.sh"
  (
    cd "$fd" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    printf 'package org.dspace.impact;\npublic class FooTest {}\n' \
      > dspace-api/src/test/java/org/dspace/impact/FooTest.java
    git add -A && git commit -qm 'index build (v1)'
    printf 'package org.dspace.impact;\npublic class FooTest { int x; }\n' \
      > dspace-api/src/test/java/org/dspace/impact/FooTest.java
    git add -A && git commit -qm 'base: commit after the index build'
    printf 'package org.dspace.impact;\npublic class FooTest {}\n' \
      > dspace-api/src/test/java/org/dspace/impact/FooTest.java
    git add -A && git commit -qm 'pr: revert of the base commit'
  ) || { fail "M6-PROV revert fixture crashed"; return; }
  bf="$(git -C "$fd" rev-parse HEAD~2)"
  base="$(git -C "$fd" rev-parse HEAD~1)"
  head="$(git -C "$fd" rev-parse HEAD)"
  [ -z "$(git -C "$fd" diff --name-only "$bf...$head")" ] \
    || { echo "  M6-PROV revert fixture: built-from...head is not empty"; ok=0; }
  grep -qxF 'dspace-api/src/test/java/org/dspace/impact/FooTest.java' \
    <<< "$(git -C "$fd" diff --name-only "$base...$head")" \
    || { echo "  M6-PROV revert fixture: base...head does not list the reverted file"; ok=0; }
  ( cd "$fd" && bash tools/test-graph/affected.sh --db /dev/null --base "$bf" --head "$head" \
      --out "$fd/out-bf-only" ) >/dev/null 2>&1
  ( cd "$fd" && bash tools/test-graph/affected.sh --db /dev/null --base "$bf" --union-base "$base" \
      --head "$head" --out "$fd/out-union" ) >/dev/null 2>&1
  if [ -s "$fd/out-bf-only/ut.csv" ]; then
    echo "  M6-PROV revert fixture: built-from-only diff selected $(cat "$fd/out-bf-only/ut.csv") (expected the under-selection)"; ok=0
  fi
  grep -qxF FooTest "$fd/out-union/ut.csv" 2>/dev/null \
    || { echo "  M6-PROV revert fixture: the union missed the reverted test"; ok=0; }
  # The workflow's CHANGED/blast list comes from this shared helper: it must
  # expose the reverted path too, or the blast/module arms narrow as before.
  got="$( cd "$fd" && . "$TG/pipeline-lib.sh" && diff_union_files "$head" "$bf" "$base" )" \
    || got="__diff_union_files_failed__"
  grep -qxF 'dspace-api/src/test/java/org/dspace/impact/FooTest.java' <<< "$got" \
    || { echo "  M6-PROV revert fixture: diff_union_files did not include the reverted file"; ok=0; }

  if [ "$ok" -eq 1 ]; then pass "M6-PROV diff base follows built-from, unioned with the PR base"
  else fail "M6-PROV provenance"; fi
}

f3
f5
f6
s2s8
s5
s4
s10
s9
ac01
toolmod
sqlforce
ac02
m6prov
r0( ) {
  local tg="$TG/TestGraph.java" af="$TG/affected.sh"
  local m="$ROOT/.github/workflows/merge-patch.yml" t="$AFFECTED_YML" ok=1
  # TestGraph: detectors + the resolve subcommand + index table plumbing.
  for pat in 'reflectionResolveCmd' 'reflection-resolve' 'reflection_sites' \
             'java/util/ServiceLoader' 'java/lang/ClassLoader' 'java/lang/reflect/' \
             'java/lang/Class' 'forName' 'dynamic' ; do
    grep -qF -- "$pat" "$tg" || { echo "  R0 TestGraph missing: $pat"; ok=0; }
  done
  # affected.sh: collects changed classes, resolves targets, writes the marker.
  grep -qF 'CHANGED_CLASSES' "$af"   || { echo "  R0 affected.sh missing CHANGED_CLASSES"; ok=0; }
  grep -qF 'force_full' "$af"        || { echo "  R0 affected.sh missing force_full"; ok=0; }
  grep -qF 'reflection-resolve' "$af" || { echo "  R0 affected.sh missing reflection-resolve call"; ok=0; }
  grep -qF 'reflection_plan.txt' "$af" || { echo "  R0 affected.sh missing resolve plan"; ok=0; }
  grep -qF -- '--bean' "$af"          || { echo "  R0 affected.sh missing Spring bean lookup"; ok=0; }
  # both workflows consume the marker.
  grep -qF 'force_full' "$t" || { echo "  R0 test-affected.yml missing force_full"; ok=0; }
  grep -qF 'force_full' "$m" || { echo "  R0 merge-patch.yml missing force_full"; ok=0; }
  # the index build must emit reflection_sites, or every run fails closed to full.
  grep -qE '"\$TG" reflection --module' "$TG/phase-module.sh" \
    || { echo "  R0 phase-module.sh does not emit reflection_sites"; ok=0; }

  # Executable: compile a class with forName/loadClass/ServiceLoader sites, run the
  # real ASM pass, then resolve constant/dynamic targets against a synthetic index.
  if ! tg_runtime_ok; then
    echo "  R0 executable fixture skipped (runtime jars / javac absent)"
  else
    local m2="${M2:-$HOME/.m2/repository}" d mod tsv rc
    d="$(newtmp)"; mod="$d/mod"
    mkdir -p "$mod/src/org/dspace/probe0" "$mod/target/classes"
    cat > "$mod/src/org/dspace/probe0/ReflectProbe.java" <<'JAVA'
package org.dspace.probe0;

import java.util.ServiceLoader;

public class ReflectProbe {
    public static Class<?> constant() throws Exception {
        return Class.forName("org.dspace.core.Plugin");
    }
    public static Class<?> dynamic(String n) throws Exception {
        return Class.forName(n);
    }
    public static Class<?> loader() throws Exception {
        return ClassLoader.getSystemClassLoader().loadClass("org.dspace.other.Dynamic");
    }
    public static ServiceLoader<Runnable> svc() {
        return ServiceLoader.load(Runnable.class);
    }
}
JAVA
    if ! javac -d "$mod/target/classes" \
         "$mod/src/org/dspace/probe0/ReflectProbe.java" 2>"$d/javac.log"; then
      echo "  R0 javac failed:"; sed 's/^/    /' "$d/javac.log"; ok=0
    elif ! M2="$m2" bash "$TG/run.sh" reflection --module "$mod" >"$d/refl.log" 2>&1; then
      echo "  R0 reflection pass failed:"; sed 's/^/    /' "$d/refl.log"; ok=0
    else
      tsv="$mod/target/test-graph/reflection_sites.tsv"
      grep -qF $'\tforName\torg.dspace.core.Plugin' "$tsv" \
        || { echo "  R0 missed the constant forName target"; ok=0; }
      [ -n "$(awk -F'\t' '$2=="forName" && $3==""{print; exit}' "$tsv")" ] \
        || { echo "  R0 missed the dynamic forName site (empty target)"; ok=0; }
      grep -qF $'\tloadClass\torg.dspace.other.Dynamic' "$tsv" \
        || { echo "  R0 missed the loadClass target"; ok=0; }
      grep -qF $'\tserviceLoader\tjava.lang.Runnable' "$tsv" \
        || { echo "  R0 missed the ServiceLoader target"; ok=0; }
    fi
    sqlite3 "$d/roadmap.sqlite" <<'SQL'
CREATE TABLE reflection_sites(owner TEXT, kind TEXT, target TEXT);
CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
INSERT INTO meta VALUES('format_version','1');
INSERT INTO reflection_sites VALUES
 ('org.dspace.probe0.ConstantCaller','forName','org.dspace.core.Plugin'),
 ('org.dspace.probe0.DynamicCaller','forName',''),
 ('org.dspace.probe0.PrefixCaller','forNamePrefix','org.dspace.svc.');
SQL
    rc=0
    printf 'org.dspace.core.Plugin\norg.dspace.probe0.DynamicCaller\norg.dspace.svc.Impl\norg.other.Unrelated\n' \
      | M2="$m2" bash "$TG/run.sh" reflection-resolve --db "$d/roadmap.sqlite" \
        >"$d/plan" 2>"$d/plan.err" || rc=$?
    if [ "$rc" -ne 0 ]; then
      echo "  R0 reflection-resolve rc=$rc:"; sed 's/^/    /' "$d/plan.err"; ok=0
    else
      grep -qF $'resolve\torg.dspace.probe0.ConstantCaller' "$d/plan" \
        || { echo "  R0 did not resolve a constant target to its caller"; ok=0; }
      grep -qF $'dynamic\torg.dspace.probe0.DynamicCaller' "$d/plan" \
        || { echo "  R0 did not fail closed on a dynamic caller"; ok=0; }
      grep -qF $'dynamic\torg.dspace.svc.Impl' "$d/plan" \
        || { echo "  R0 did not fail closed on a border target"; ok=0; }
      grep -qF 'org.other.Unrelated' "$d/plan" \
        && { echo "  R0 flagged an unrelated class"; ok=0; }
    fi
    # Current format but no reflection model: the probe must fail on the
    # reflection cause, not on the format gate.
    sqlite3 "$d/stale.sqlite" "CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
      INSERT INTO meta VALUES('format_version','1');"
    rc=0
    printf 'org.dspace.core.Plugin\n' \
      | M2="$m2" bash "$TG/run.sh" reflection-resolve --db "$d/stale.sqlite" \
        >/dev/null 2>"$d/stale.err" || rc=$?
    { [ "$rc" -eq 3 ] && grep -q 'no reflection_sites' "$d/stale.err"; } \
      || { echo "  R0 stale index did not fail closed for the reflection cause (rc=$rc)"; ok=0; }
  fi

  if [ "$ok" -eq 1 ]; then pass "R0 reflection safety net (extract -> resolve -> marker -> workflows)"
  else fail "R0 reflection safety net wiring"; fi
}
r0

r1() {
  local tg="$TG/TestGraph.java" ok=1
  # Phase 2 string/border analysis: constant-folded concat + package borders.
  for pat in 'RE_BORDER' 'borderPrefix' 'StringConcatFactory' 'visitInvokeDynamicInsn' \
             '"Prefix"' 'borders.add' 'cls.startsWith(p)' ; do
    grep -qF -- "$pat" "$tg" || { echo "  R1 TestGraph missing: $pat"; ok=0; }
  done

  # Executable: a concatenated / StringBuilder / String.format target must become a
  # namespace border; a local constant must still resolve to its literal target.
  if ! tg_runtime_ok; then
    echo "  R1 executable fixture skipped (runtime jars / javac absent)"
  else
    local m2="${M2:-$HOME/.m2/repository}" d mod tsv
    d="$(newtmp)"; mod="$d/mod"
    mkdir -p "$mod/src/org/dspace/probe1" "$mod/target/classes"
    cat > "$mod/src/org/dspace/probe1/BorderProbe.java" <<'JAVA'
package org.dspace.probe1;

public class BorderProbe {
    public static Class<?> concat(String n) throws Exception {
        return Class.forName("org.dspace." + n);
    }
    public static Class<?> sb(String n) throws Exception {
        return Class.forName(new StringBuilder("org.dspace.svc.").append(n).toString());
    }
    public static Class<?> formatted(String n) throws Exception {
        return Class.forName(String.format("org.dspace.fmt.%s", n));
    }
    public static Class<?> local() throws Exception {
        String c = "org.dspace.core.Plugin";
        return Class.forName(c);
    }
}
JAVA
    if ! javac -d "$mod/target/classes" \
         "$mod/src/org/dspace/probe1/BorderProbe.java" 2>"$d/javac.log"; then
      echo "  R1 javac failed:"; sed 's/^/    /' "$d/javac.log"; ok=0
    elif ! M2="$m2" bash "$TG/run.sh" reflection --module "$mod" >"$d/refl.log" 2>&1; then
      echo "  R1 reflection pass failed:"; sed 's/^/    /' "$d/refl.log"; ok=0
    else
      tsv="$mod/target/test-graph/reflection_sites.tsv"
      grep -qF $'\tforNamePrefix\torg.dspace.svc.' "$tsv" \
        || { echo "  R1 missed the StringBuilder border"; ok=0; }
      grep -qF $'\tforNamePrefix\torg.dspace.fmt.' "$tsv" \
        || { echo "  R1 missed the String.format border (G3)"; ok=0; }
      grep -qF $'\tforNamePrefix\torg.dspace.' "$tsv" \
        || { echo "  R1 missed the concat border"; ok=0; }
      grep -qF $'\tforName\torg.dspace.core.Plugin' "$tsv" \
        || { echo "  R1 lost local-constant propagation"; ok=0; }
    fi
  fi

  if [ "$ok" -eq 1 ]; then pass "R1 string/border analysis (concat/StringBuilder/format -> border)"
  else fail "R1 string/border analysis"; fi
}
r1

r2() {
  local af="$TG/affected.sh" ok=1
  # Phase-3 static wiring: a single refine pass over the diff replaces the per-file
  # class-level `impacted --file` lookup for changed .java.
  for pat in 'HAVE_JAVA' 'refine --csv --db "$DB" --diff' 'diff.patch' ; do
    grep -qF -- "$pat" "$af" || { echo "  R2 affected.sh missing: $pat"; ok=0; }
  done
  if grep -qF -- 'impacted --csv --db "$DB" --file "$REPO/$f"' "$af"; then
    echo "  R2 java arm still calls class-level impacted --file"; ok=0
  fi
  # Phase-3 functional: with a stubbed tool, the refined set must be what affected.sh
  # emits for a changed .java, and no class-level --file lookup may be issued.
  local dir base head ut
  dir="$(newtmp)"
  mkdir -p "$dir/tools/test-graph"
  cp "$af" "$dir/tools/test-graph/affected.sh"
  cat > "$dir/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
echo "$*" >> "$STUB_LOG"
case "$*" in *"refine --csv"*) echo NarrowedTest ;; esac
exit 0
STUB
  chmod +x "$dir/tools/test-graph/run.sh"
  touch "$dir/db.sqlite"
  (
    cd "$dir" || exit 1
    git init -q .
    git config user.email t@t.t; git config user.name t
    mkdir -p dspace-api/src/main/java/org/dspace/impact
    printf 'base\n' > dspace-api/README
    git add -A && git commit -qm base
    base="$(git rev-parse HEAD)"
    printf 'package org.dspace.impact;\npublic class Changed {}\n' \
      > dspace-api/src/main/java/org/dspace/impact/Changed.java
    git add -A && git commit -qm add
    head="$(git rev-parse HEAD)"
    export STUB_LOG="$dir/stub.log"; : > "$STUB_LOG"
    bash tools/test-graph/affected.sh --db "$dir/db.sqlite" --base "$base" --head "$head" \
      --out "$dir/out" >/dev/null 2>&1
  ) || { fail "R2 affected.sh run crashed"; return; }
  ut="$(cat "$dir/out/ut.csv" 2>/dev/null || true)"
  if [ "$ut" != "NarrowedTest" ] || ! grep -q 'refine' "$dir/stub.log" \
     || grep -q -- '--file' "$dir/stub.log"; then
    ok=0
    echo "  R2 functional: ut='$ut' (want NarrowedTest); refine_called=$(grep -c refine "$dir/stub.log" 2>/dev/null || echo 0); file_lookup=$(grep -c -- '--file' "$dir/stub.log" 2>/dev/null || echo 0)"
  fi
  if [ "$ok" -eq 1 ]; then pass "R2 method-level refine wired (java -> refine, no class-level --file)"
  else fail "R2 refine wiring"; fi
}
r2

r3() {
  local tg="$TG/TestGraph.java" ok=1
  # Phase 4 dynamic-dispatch edges: invokedynamic bootstrap/handles, class literals,
  # method handles and ConstantDynamic are extracted as class references.
  for pat in 'addValue' 'ConstantDynamic' 'getBootstrapMethod' 'org.objectweb.asm.Handle' '"indy"' ; do
    grep -qF -- "$pat" "$tg" || { echo "  R3 TestGraph missing: $pat"; ok=0; }
  done

  # Executable: a class referenced ONLY via a method handle (`Helper::name`) or a
  # class literal (`Helper.class`) must still produce a static edge to Helper.
  if ! tg_runtime_ok; then
    echo "  R3 executable fixture skipped (runtime jars / javac absent)"
  else
    local m2="${M2:-$HOME/.m2/repository}" d mod
    d="$(newtmp)"; mod="$d/mod"
    mkdir -p "$mod/src/org/dspace/probe3" "$mod/target/classes"
    cat > "$mod/src/org/dspace/probe3/Helper.java" <<'JAVA'
package org.dspace.probe3;

class Helper {
    static String name() {
        return "h";
    }
}
JAVA
    cat > "$mod/src/org/dspace/probe3/EdgeProbe.java" <<'JAVA'
package org.dspace.probe3;

import java.util.function.Supplier;

public class EdgeProbe {
    public static Supplier<String> ref() {
        return Helper::name;
    }
    public static Class<?> lit() {
        return Helper.class;
    }
}
JAVA
    if ! javac -d "$mod/target/classes" \
         "$mod/src/org/dspace/probe3/Helper.java" \
         "$mod/src/org/dspace/probe3/EdgeProbe.java" 2>"$d/javac.log"; then
      echo "  R3 javac failed:"; sed 's/^/    /' "$d/javac.log"; ok=0
    elif ! M2="$m2" bash "$TG/run.sh" static --module "$mod" >"$d/static.log" 2>&1; then
      echo "  R3 static pass failed:"; sed 's/^/    /' "$d/static.log"; ok=0
    else
      grep -qF $'org.dspace.probe3.EdgeProbe\torg.dspace.probe3.Helper' \
        "$mod/target/test-graph/edges.tsv" \
        || { echo "  R3 missed the method-handle/class-literal edge"; ok=0; }
    fi
  fi

  if [ "$ok" -eq 1 ]; then pass "R3 dynamic-dispatch edges extracted (indy/handles/class literals)"
  else fail "R3 dynamic-dispatch edge wiring"; fi
}
r3

s12() {
  local split="$TG/split-tests.sh" ok=1 dir base head
  # Static: the fail-loud path exists.
  for pat in 'UNMATCHED_TESTS' 'match neither' 'exit 1'; do
    grep -qF -- "$pat" "$split" || { echo "  S12 split-tests missing: $pat"; ok=0; }
  done
  dir="$(newtmp)"
  # Runnable class with a non-conventional name must NOT be silently dropped.
  mkdir -p "$dir/bad/src/test/java/org/x"
  printf 'package org.x;\nimport org.junit.Test;\npublic class FooSpec { @Test public void a(){} }\n' \
    > "$dir/bad/src/test/java/org/x/FooSpec.java"
  if bash "$split" --module "$dir/bad" --total 2 >"$dir/bad.log" 2>&1; then
    echo "  S12: FooSpec (@Test, unmatched name) did not fail loud"; ok=0
  elif ! grep -q 'match neither' "$dir/bad.log"; then
    echo "  S12: FooSpec failed but without the missing-include message"; ok=0
  fi
  # A helper (no test annotation) and a normal *Test must both pass, BarTest sharded.
  mkdir -p "$dir/ok/src/test/java/org/x"
  printf 'package org.x;\nimport org.junit.Test;\npublic class BarTest { @Test public void a(){} }\n' \
    > "$dir/ok/src/test/java/org/x/BarTest.java"
  printf 'package org.x;\npublic class Helper { public static int x=1; }\n' \
    > "$dir/ok/src/test/java/org/x/Helper.java"
  if ! bash "$split" --module "$dir/ok" --total 2 >"$dir/ok.log" 2>&1; then
    echo "  S12: helper-only module should not fail"; ok=0
  elif ! grep -rq 'BarTest' "$dir/ok/target/test-graph"; then
    echo "  S12: BarTest was not sharded"; ok=0
  fi
  if [ "$ok" -eq 1 ]; then pass "S12 split-tests fails loud on annotation-bearing unsharded tests"
  else fail "S12 split-tests silent-drop guard"; fi
}
s12

s7() {
  local pc="$ROOT/dspace-test-trace/src/main/java/org/dspace/testtrace/PerTestCoverage.java" ok=1
  [ -f "$pc" ] || { fail "S7 PerTestCoverage.java not found"; return; }
  # Unique per-invocation key: a STABLE per-method invocation number appended to the
  # sanitized stem, so parameterized tests / retries no longer overwrite one file,
  # yet the key is identical across builds (no unbounded growth on merge).
  for pat in 'AtomicInteger' 'INVOCATIONS' 'ConcurrentHashMap' '"__"' 'Outer$Inner' '[^a-zA-Z0-9.$_-]' 'execFileName('; do
    grep -qF -- "$pat" "$pc" || { echo "  S7 PerTestCoverage missing: $pat"; ok=0; }
  done
  # The volatile pid/seq scheme (unstable keys) must be gone.
  if grep -qF 'ProcessHandle' "$pc"; then
    echo "  S7 still uses the volatile JVM-pid suffix"; ok=0
  fi
  # The old truncating single-file key must be gone.
  if grep -qF 'safe + ".exec"' "$pc"; then
    echo "  S7 still uses the truncating single-file key"; ok=0
  fi

  # Cross-build-path consistency: the shard (impact-index) and incremental
  # (merge-patch) paths must both install the listener from source. The
  # `cache: maven` key only reflects pom.xml, so a listener source change would
  # otherwise leave shards with a stale jar and emit plain keys while
  # merge-patch emits `__N` keys.
  local ii="$ROOT/.github/workflows/impact-index.yml" mp="$ROOT/.github/workflows/merge-patch.yml"
  grep -qF 'Rebuild dspace-test-trace listener from source' "$ii" \
    || { echo "  S7 impact-index does not rebuild the listener per shard"; ok=0; }
  grep -qF 'maven.build.cache.enabled=false' "$ii" \
    || { echo "  S7 impact-index listener install does not bypass the build cache"; ok=0; }
  grep -qF 'repository/org/dspace/dspace-test-trace' "$ii" \
    || { echo "  S7 impact-index does not purge the cached listener"; ok=0; }
  grep -qF 'install -f dspace-test-trace/pom.xml' "$mp" \
    || { echo "  S7 merge-patch does not install the listener in-job"; ok=0; }
  grep -qF 'deliberately NOT used' "$mp" \
    || { echo "  S7 merge-patch unexpectedly enables the build cache"; ok=0; }

  # Executable: compile the real listener and call execFileName twice — the names
  # must differ (no overwrite) and `$` must survive the sanitizer (nested selectable).
  local cp="" j
  for a in org/junit/platform/junit-platform-launcher \
           org/junit/platform/junit-platform-engine \
           org/junit/platform/junit-platform-commons \
           org/opentest4j/opentest4j org/apiguardian/apiguardian-api; do
    j="$(find_jar "$a")"; [ -n "$j" ] && cp="$cp:$j"
  done
  cp="${cp#:}"
  if [ -z "$cp" ] || ! command -v javac >/dev/null 2>&1; then
    echo "  S7 executable fixture skipped (junit-platform jars / javac absent)"
  else
    local d rc
    d="$(newtmp)"
    cat > "$d/S7Probe.java" <<'JAVA'
package org.dspace.testtrace;

public class S7Probe {
    public static void main(String[] args) {
        String a = PerTestCoverage.execFileName("org.x.Outer$Inner", "case1");
        String b = PerTestCoverage.execFileName("org.x.Outer$Inner", "case1");
        if (a.equals(b)) { System.err.println("overwrite: " + a); System.exit(1); }
        if (!a.contains("org.x.Outer$Inner.case1")) {
            System.err.println("dropped-': " + a); System.exit(2);
        }
        if (!a.matches("org\\.x\\.Outer\\$Inner\\.case1__[0-9]+")) {
            System.err.println("bad-shape: " + a); System.exit(3);
        }
        if (!a.endsWith("__1") || !b.endsWith("__2")) {
            System.err.println("unstable-counter: " + a + " / " + b); System.exit(4);
        }
        System.out.println(a);
        System.out.println(b);
    }
}
JAVA
    rc=0
    javac -cp "$cp" -d "$d" "$d/S7Probe.java" "$pc" >"$d/javac.log" 2>&1 || rc=$?
    if [ "$rc" -ne 0 ]; then
      echo "  S7 javac failed:"; sed 's/^/    /' "$d/javac.log"; ok=0
    else
      rc=0
      java -cp "$d:$cp" org.dspace.testtrace.S7Probe >"$d/run.log" 2>&1 || rc=$?
      if [ "$rc" -ne 0 ]; then
        echo "  S7 execFileName probe failed rc=$rc:"; sed 's/^/    /' "$d/run.log"; ok=0
      fi
    fi
  fi

  if [ "$ok" -eq 1 ]; then pass "S7 per-invocation coverage keys (distinct names; \$ preserved)"
  else fail "S7 per-invocation keys"; fi
}
s7

s14() {
  local wfdir="$ROOT/.github/workflows" ok=1 report
  # S14: every external action must be pinned to a full 40-hex commit SHA, with the
  # human-readable tag kept in a trailing comment. Local reusable workflows (./...)
  # and docker:// refs are exempt. Parsed from the raw YAML so the pin and the
  # comment are validated together (not a substring tautology).
  if ! command -v python3 >/dev/null 2>&1; then
    echo "  S14 parse probe skipped (python3 absent)"
  else
    report="$(python3 - "$wfdir" <<'PY'
import pathlib, re, sys

root = pathlib.Path(sys.argv[1])
pat = re.compile(r'^\s*-?\s*uses:\s*["\']?(\S+?)["\']?\s*(?:#\s*(\S+))?\s*$')
bad = []
for f in sorted(root.glob('*.yml')):
    for n, line in enumerate(f.read_text().splitlines(), 1):
        m = pat.match(line)
        if not m:
            continue
        ref = m.group(1)
        if ref.startswith('./') or ref.startswith('docker://'):
            continue
        if '@' not in ref:
            bad.append(f"{f.name}:{n}: unpinned {ref}")
            continue
        name, _, pin = ref.rpartition('@')
        if not re.fullmatch(r'[0-9a-f]{40}', pin):
            bad.append(f"{f.name}:{n}: not a 40-hex SHA: {ref}")
        elif not m.group(2):
            bad.append(f"{f.name}:{n}: missing tag comment: {ref}")
for b in bad:
    print(b)
PY
)"
    if [ -n "$report" ]; then
      echo "  S14 unpinned/mis-pinned external action(s):"
      printf '%s\n' "$report" | sed 's/^/    /'
      ok=0
    fi
  fi
  # A pinned entry must keep the original tag as a comment for readability.
  if ! grep -rqE 'uses: actions/checkout@[0-9a-f]{40} # v7' "$wfdir"/*.yml; then
    echo "  S14 actions/checkout pin comment missing"; ok=0
  fi
  if [ "$ok" -eq 1 ]; then pass "S14 all external actions pinned by commit SHA (parsed)"
  else fail "S14 actions not pinned by SHA"; fi
}
s14

s1() {
  local wf="$ROOT/.github/workflows/gate-integrity.yml" co="$ROOT/.github/CODEOWNERS" ok=1
  # S1: an immutable pull_request_target gate must flag PRs that edit the pipeline
  # itself, and CODEOWNERS must name the protected paths for reviewer enforcement.
  [ -f "$wf" ] || { echo "  S1 gate-integrity.yml missing"; ok=0; }
  [ -f "$co" ] || { echo "  S1 CODEOWNERS missing"; ok=0; }
  if [ -f "$wf" ]; then
    grep -qF 'pull_request_target' "$wf" || { echo "  S1 gate is not pull_request_target"; ok=0; }
    grep -qF 'exit 1' "$wf" || { echo "  S1 gate does not fail the check"; ok=0; }
    grep -qF '\.github/' "$wf" || { echo "  S1 gate missing .github/ path"; ok=0; }
    grep -qF 'tools/' "$wf" || { echo "  S1 gate missing tools/ path"; ok=0; }
    grep -qF 'dspace-test-trace/' "$wf" || { echo "  S1 gate missing dspace-test-trace/ path"; ok=0; }
    grep -qF 'pom\.xml' "$wf" || { echo "  S1 gate missing pom.xml path"; ok=0; }
  fi
  if [ -f "$co" ]; then
    grep -qF '/.github/' "$co" || { echo "  S1 CODEOWNERS missing /.github/"; ok=0; }
    grep -qF '/tools/' "$co" || { echo "  S1 CODEOWNERS missing /tools/"; ok=0; }
    grep -qF '/dspace-test-trace/' "$co" || { echo "  S1 CODEOWNERS missing /dspace-test-trace/"; ok=0; }
    grep -qF 'pom.xml' "$co" || { echo "  S1 CODEOWNERS missing pom.xml"; ok=0; }
  fi

  # S1 executable probe (G1/G2): extract the gate's OWN run-script from the workflow
  # and execute it against a stubbed `gh`. It must fail on (a) a rename of a
  # protected file OUT of its prefix (previous_filename) and (b) a file list that
  # GitHub's 3000-entry cap truncated; it must pass on an inert PR. This replaces a
  # pure grep tautology with behaviour the gate actually exhibits.
  if [ -f "$wf" ]; then
    if ! command -v python3 >/dev/null 2>&1 || ! command -v jq >/dev/null 2>&1; then
      echo "  S1 executable probe skipped (python3/jq unavailable)"
    else
      local gd; gd="$(mktemp -d 2>/dev/null)" || gd=""
      if [ -z "$gd" ]; then
        echo "  S1 executable probe skipped (mktemp failed)"
      else
        python3 - "$wf" >"$gd/gate.sh" <<'PY' 2>/dev/null || true
import sys, yaml
wf = yaml.safe_load(open(sys.argv[1]))
for job in wf.get("jobs", {}).values():
    for step in job.get("steps", []):
        if "run" in step:
            sys.stdout.write(step["run"])
PY
        if [ ! -s "$gd/gate.sh" ]; then
          echo "  S1 executable probe skipped (could not extract run-script)"
        else
          sed -e 's/\${{ github.repository }}/test\/repo/g' \
              -e 's/\${{ github.event.pull_request.number }}/1/g' \
              "$gd/gate.sh" >"$gd/gate.run.sh"
          mkdir -p "$gd/bin"
          cat >"$gd/bin/gh" <<'GH'
#!/usr/bin/env bash
args="$*"
case "$FAKE_MODE" in
  rename)
    case "$args" in
      */files*) printf '%s\n' '{"filename":"dspace-api/Foo.java"}' \
                                '{"filename":"tools/test-graph/x.sh.new","previous_filename":"tools/test-graph/x.sh"}';;
      *) echo 2;;
    esac;;
  overcap)
    case "$args" in
      */files*) printf '%s\n' '{"filename":"dspace-api/Foo.java"}';;
      *) echo 5000;;
    esac;;
  inert)
    case "$args" in
      */files*) printf '%s\n' '{"filename":"dspace-api/Foo.java"}';;
      *) echo 1;;
    esac;;
  pom)
    case "$args" in
      */files*) printf '%s\n' '{"filename":"pom.xml"}';;
      *) echo 1;;
    esac;;
esac
GH
          chmod +x "$gd/bin/gh"
          local rc
          FAKE_MODE=rename PATH="$gd/bin:$PATH" GH_TOKEN=dummy bash "$gd/gate.run.sh" >"$gd/o1" 2>&1; rc=$?
          [ "$rc" -ne 0 ] || { echo "  S1 gate MISSED a rename-out of a protected path"; ok=0; }
          grep -q 'modifies the test pipeline' "$gd/o1" || { echo "  S1 gate rename path gave no reason"; ok=0; }
          FAKE_MODE=overcap PATH="$gd/bin:$PATH" GH_TOKEN=dummy bash "$gd/gate.run.sh" >"$gd/o2" 2>&1; rc=$?
          [ "$rc" -ne 0 ] || { echo "  S1 gate MISSED an over-cap file list"; ok=0; }
          grep -q 'Cannot fully enumerate' "$gd/o2" || { echo "  S1 gate over-cap path gave no reason"; ok=0; }
          FAKE_MODE=inert PATH="$gd/bin:$PATH" GH_TOKEN=dummy bash "$gd/gate.run.sh" >"$gd/o3" 2>&1; rc=$?
          [ "$rc" -eq 0 ] || { echo "  S1 gate false-positives on an inert PR"; ok=0; }
          FAKE_MODE=pom PATH="$gd/bin:$PATH" GH_TOKEN=dummy bash "$gd/gate.run.sh" >"$gd/o4" 2>&1; rc=$?
          [ "$rc" -ne 0 ] || { echo "  S1 gate MISSED a protected pom.xml change"; ok=0; }
          grep -q 'modifies the test pipeline' "$gd/o4" || { echo "  S1 gate pom.xml path gave no reason"; ok=0; }
        fi
        rm -rf "$gd"
      fi
    fi
  fi

  if [ "$ok" -eq 1 ]; then pass "S1 immutable gate-integrity check + CODEOWNERS (executable rename/over-cap probe)"
  else fail "S1 gate-integrity"; fi
}

g6() {
  local tg="$TG/TestGraph.java" mp="$ROOT/.github/workflows/merge-patch.yml" ok=1
  # G6/H4: stale test keys must be pruned (build + aggregate) and the merge-patch
  # full-reactor run must pass the compiled test-classes so the prune can fire.
  for pat in 'compiledClasses(' 'testClassOf(' 'testClassRoots(' '--test-classes' \
             'stale per-test key(s)' 'stale test key(s)'; do
    grep -qF -- "$pat" "$tg" || { echo "  G6 TestGraph.java missing: $pat"; ok=0; }
  done
  for pat in 'prune=$BLAST' '--test-classes' 'steps.affected.outputs.prune'; do
    grep -qF -- "$pat" "$mp" || { echo "  G6 merge-patch.yml missing: $pat"; ok=0; }
  done

  # Executable: exercise the real `aggregate` prune against a tiny synthetic DB.
  # Skipped when the test-graph runtime jars are not in the local .m2 (CI).
  local m2="${M2:-$HOME/.m2/repository}" j
  local jars_ok=1
  for j in org/jacoco/org.jacoco.core org/ow2/asm/asm org/ow2/asm/asm-tree \
           org/ow2/asm/asm-commons org/xerial/sqlite-jdbc; do
    [ -n "$(find "$m2/$j" -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | head -1)" ] \
      || jars_ok=0
  done
  if [ "$jars_ok" -eq 0 ] || ! command -v sqlite3 >/dev/null 2>&1; then
    echo "  G6 executable prune probe skipped (runtime jars / sqlite3 absent)"
  else
    local d mod src out1 out2 rc
    d="$(newtmp)"; mod="$d/mod"; src="$d/src.sqlite"
    mkdir -p "$mod/target/test-classes/org/x"
    : > "$mod/target/test-classes/org/x/KeepTest.class"
    sqlite3 "$src" <<'SQL'
CREATE TABLE class_refs(from_c TEXT,to_c TEXT,kind TEXT);
CREATE TABLE cov_test(id INTEGER PRIMARY KEY,name TEXT);
CREATE TABLE cov_class(id INTEGER PRIMARY KEY,name TEXT);
CREATE TABLE cov_data(class_id INTEGER PRIMARY KEY,blob BLOB);
CREATE TABLE property_refs(from_c TEXT,key TEXT,kind TEXT);
CREATE TABLE bean_refs(from_c TEXT,ref TEXT,kind TEXT);
CREATE TABLE config_keys(file TEXT,key TEXT);
CREATE TABLE bean_decls(file TEXT,bean_type TEXT,bean_id TEXT);
CREATE TABLE config_consumers(file TEXT,class TEXT);
CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
INSERT INTO meta VALUES('format_version','1');
INSERT INTO cov_test VALUES (0,'org.x.KeepTest.probe'),(1,'org.x.GoneTest.probe');
PRAGMA user_version=1;
SQL
    rc=0
    M2="$m2" bash "$TG/run.sh" aggregate --out "$d/out1.sqlite" --db "$src" \
      --test-classes "$mod/target/test-classes" > "$d/log1" 2>&1 || rc=$?
    if [ "$rc" -ne 0 ]; then
      echo "  G6 aggregate (--test-classes) failed rc=$rc:"; sed 's/^/    /' "$d/log1"; ok=0
    else
      local names
      names="$(sqlite3 "$d/out1.sqlite" 'SELECT name FROM cov_test' 2>/dev/null)"
      printf '%s\n' "$names" | grep -q 'org.x.KeepTest.probe' || { echo "  G6 pruned a live test class"; ok=0; }
      printf '%s\n' "$names" | grep -q 'org.x.GoneTest.probe' && { echo "  G6 kept a stale test class"; ok=0; }
    fi
    rc=0
    M2="$m2" bash "$TG/run.sh" aggregate --out "$d/out2.sqlite" --db "$src" \
      > "$d/log2" 2>&1 || rc=$?
    if [ "$rc" -ne 0 ]; then
      echo "  G6 aggregate (no --test-classes) failed rc=$rc:"; sed 's/^/    /' "$d/log2"; ok=0
    else
      local names2
      names2="$(sqlite3 "$d/out2.sqlite" 'SELECT name FROM cov_test' 2>/dev/null)"
      printf '%s\n' "$names2" | grep -q 'org.x.GoneTest.probe' || { echo "  G6 pruned without test-classes (unsafe)"; ok=0; }
    fi
  fi

  if [ "$ok" -eq 1 ]; then pass "G6 stale test-key pruning (build + aggregate + merge-patch wiring)"
  else fail "G6 stale test-key pruning"; fi
}

# ---------------------------------------------------------------------------
# SHADOW - M5 shadow validation: the report CLI decides on real fixtures, the
# reference converter runs on XML fixtures and the shadow workflow's decision
# and selective-download bodies are executed, not grepped.
#   * ShadowReportCommand: zero false negatives -> exit 0, one unexplained
#     false negative -> exit 1, a missed dependency -> exit 1, invalid input
#     -> exit 2; conflicting output paths are rejected; published reports
#     aggregate.
#   * shadow-reference.py: root-level surefire XML maps to module ".", a class
#     whose tests all passed is still emitted DONE, truncated XML is recorded,
#     and reactor completeness follows the recorded module outcomes.
#   * shadow-validation.yml: pull_request trigger; `shadow` label, force flag
#     or the documented 10% live sample gates the run; the monthly cap and the
#     concurrency group are enforced; the full reference suite has an explicit
#     360-minute timeout and runs fail-at-end; the reactor status gates the
#     report; failures are rerun; the bound artifacts are uploaded.
#   * mutation probes: dropping the flaky exclusion (caught or missed) must
#     change the fixture outcome, so the probe depends on the fix, not only on
#     the unit test.
# The Java probe compiles the scheduler sources with javac and the Jackson jars
# from the local .m2; it is skipped on a bare CI runner.
# ---------------------------------------------------------------------------
shadow_runtime_ok() {
  command -v javac >/dev/null 2>&1 || return 1
  command -v java >/dev/null 2>&1 || return 1
  local j
  for j in com/fasterxml/jackson/core/jackson-databind \
           com/fasterxml/jackson/core/jackson-core \
           com/fasterxml/jackson/core/jackson-annotations; do
    [ -n "$(find_jar "$j")" ] || return 1
  done
  return 0
}

shadow_decision_body() {
  awk '
    /# >>> SHADOW: decision body/ { f=1; next }
    /# <<< SHADOW: decision body/ { exit }
    f { print }
  ' "$SHADOW_YML" | sed 's/^          //'
}

shadow_download_body() {
  awk '
    /# >>> SHADOW: selective download/ { f=1; next }
    /# <<< SHADOW: selective download/ { exit }
    f { print }
  ' "$SHADOW_YML" | sed 's/^          //'
}

# Runs the workflow decision body and prints the GITHUB_OUTPUT it produced.
shadow_decide() { # $1=dir $2=pr number $3=labels $4=force [$5=used] [$6=cap]
  : > "$1/github-output"
  GITHUB_OUTPUT="$1/github-output" PR_NUMBER="$2" PR_LABELS="$3" \
    SAMPLE_RATE=10 FORCE_SHADOW="$4" \
    SHADOW_RUNS_THIS_MONTH="${5:-0}" SHADOW_MONTHLY_CAP="${6:-20}" \
    bash "$1/decision.sh"
  cat "$1/github-output"
}

shadow() {
  local ok=1 d body cp classes rc ref
  if [ ! -f "$SHADOW_YML" ]; then fail "SHADOW workflow missing: $SHADOW_YML"; return; fi
  body="$(shadow_decision_body)"
  if [ -z "$body" ]; then fail "SHADOW could not extract the decision body"; return; fi
  printf '%s\n' "$body" | bash -n \
    || { echo "  SHADOW decision body is not valid bash"; ok=0; }

  d="$(newtmp)"
  printf '%s\n' "$body" > "$d/decision.sh"
  [ "$(shadow_decide "$d" 55 '' false)" = "run=false" ] \
    || { echo "  SHADOW an unsampled, unlabeled PR ran"; ok=0; }
  [ "$(shadow_decide "$d" 105 '' false)" = "run=true" ] \
    || { echo "  SHADOW a sampled PR was skipped"; ok=0; }
  [ "$(shadow_decide "$d" 55 'bug,shadow' false)" = "run=true" ] \
    || { echo "  SHADOW a labeled PR was skipped"; ok=0; }
  [ "$(shadow_decide "$d" 55 '' true)" = "run=true" ] \
    || { echo "  SHADOW a forced PR was skipped"; ok=0; }
  [ "$(shadow_decide "$d" 55 'shadow-mode' false)" = "run=false" ] \
    || { echo "  SHADOW a label substring matched"; ok=0; }
  [ "$(shadow_decide "$d" 105 '' false 19)" = "run=true" ] \
    || { echo "  SHADOW a sampled PR was skipped below the cap"; ok=0; }
  [ "$(shadow_decide "$d" 105 '' false 20)" = "run=false" ] \
    || { echo "  SHADOW the monthly cap was not enforced on the sample"; ok=0; }
  [ "$(shadow_decide "$d" 105 '' true 20)" = "run=false" ] \
    || { echo "  SHADOW the monthly cap was not enforced on a forced run"; ok=0; }
  [ "$(shadow_decide "$d" 55 'shadow' false 20)" = "run=true" ] \
    || { echo "  SHADOW the explicit shadow label did not override the cap"; ok=0; }

  # The selective download body: executed against a stub gh, a hit and a miss.
  printf '%s\n' "$(shadow_download_body)" > "$d/download.sh"
  if [ ! -s "$d/download.sh" ]; then
    echo "  SHADOW could not extract the selective download body"; ok=0
  else
    mkdir -p "$d/bin" "$d/fixtures/execution-results" "$d/fixtures/execution-plan"
    printf '[]\n' > "$d/fixtures/execution-results/execution-results.json"
    printf '{}\n' > "$d/fixtures/execution-plan/execution-plan.json"
    cat > "$d/bin/gh" <<'STUB'
#!/usr/bin/env bash
if [ "$1 $2" = "run list" ]; then
  [ "${GH_NO_RUN:-0}" = "1" ] || echo 123
  exit 0
fi
if [ "$1 $2" = "run download" ]; then
  shift 2
  name=""; dest=""
  while [ $# -gt 0 ]; do
    case "$1" in
      -n) name="$2"; shift 2 ;;
      -D) dest="$2"; shift 2 ;;
      *) shift ;;
    esac
  done
  src="${GH_FIXTURES:-}/$name"
  [ -d "$src" ] || exit 1
  mkdir -p "$dest"; cp -R "$src"/. "$dest"/
  exit 0
fi
exit 1
STUB
    chmod +x "$d/bin/gh"
    mkdir -p "$d/work1" "$d/work2"
    ( cd "$d/work1" \
      && PATH="$d/bin:$PATH" GH_FIXTURES="$d/fixtures" GH_TOKEN=x \
        GITHUB_REPOSITORY=acme/dspace HEAD_SHA=abc123 HEAD_REF=main \
        GITHUB_OUTPUT="$d/out1" bash "$d/download.sh" ) >/dev/null 2>&1
    grep -q 'available=true' "$d/out1" 2>/dev/null \
      && [ -f "$d/work1/target/test-graph/selective/execution-results.json" ] \
      && [ -f "$d/work1/target/test-graph/selective/execution-plan.json" ] \
      || { echo "  SHADOW selective download body did not fetch the artifacts"; ok=0; }
    ( cd "$d/work2" \
      && PATH="$d/bin:$PATH" GH_FIXTURES="$d/fixtures" GH_NO_RUN=1 GH_TOKEN=x \
        GITHUB_REPOSITORY=acme/dspace HEAD_SHA=abc123 HEAD_REF=main \
        GITHUB_OUTPUT="$d/out2" bash "$d/download.sh" ) >/dev/null 2>&1
    grep -q 'available=false' "$d/out2" 2>/dev/null \
      && grep -q 'NOT MEASURED' "$d/work2/target/test-graph/shadow/shadow-summary.txt" \
      || { echo "  SHADOW a missing artifact was not surfaced as not measured"; ok=0; }
  fi

  if command -v python3 >/dev/null 2>&1 && python3 -c 'import yaml' 2>/dev/null; then
    python3 - "$SHADOW_YML" <<'PY' || { echo "  SHADOW workflow structure is wrong"; ok=0; }
import sys, yaml
doc = yaml.safe_load(open(sys.argv[1]))
triggers = doc.get('on', doc.get(True))
assert 'pull_request' in triggers, 'pull_request trigger missing'
concurrency = doc.get('concurrency') or {}
assert 'shadow-validation' in str(concurrency.get('group')), concurrency
assert concurrency.get('cancel-in-progress') is False, concurrency
jobs = doc['jobs']
assert {'decide', 'shadow'} <= set(jobs), jobs
decide, shadow = jobs['decide'], jobs['shadow']
for name, job in jobs.items():
    assert job.get('continue-on-error') is True, f'{name} is not fail-open'
assert shadow.get('timeout-minutes') == 360, 'shadow job timeout must be 360'
assert shadow.get('needs') == 'decide', shadow.get('needs')
assert 'needs.decide.outputs.run' in (shadow.get('if') or ''), shadow.get('if')
decision = next(s for s in decide['steps'] if s.get('id') == 'decision')
env = decision['env']
assert env['SAMPLE_RATE'] == '10', 'sample rate must be documented as 10%'
assert env['SHADOW_MONTHLY_CAP'] == '20', env
assert 'SHADOW_RUNS_THIS_MONTH' in env, env
budget = next(s for s in decide['steps'] if s.get('id') == 'budget')
assert 'GH_TOKEN' in (budget.get('env') or {}), budget
steps = shadow['steps']
full = next(s for s in steps if s.get('name') == 'Run full reference suite')
assert full.get('timeout-minutes') == 360, 'full suite timeout must be 360'
assert full.get('continue-on-error') is True, 'full suite must be fail-open'
run = full.get('run') or ''
assert 'mvn -B -V -fae install -P-assembly' in run, run
assert '-DskipUnitTests=false' in run and '-DskipIntegrationTests=false' in run, run
download = next(s for s in steps if s.get('name') == 'Download selective plan and results')
assert 'execution-results' in (download.get('run') or ''), 'selective results not downloaded'
assert 'execution-plan' in (download.get('run') or ''), 'selective plan not downloaded'
record = next(s for s in steps if s.get('name') == 'Record full reference results')
assert 'shadow-reference.py' in (record.get('run') or ''), record
assert '--status' in (record.get('run') or ''), record
rerun = next(s for s in steps if s.get('name') == 'Rerun failures once for flaky evidence')
assert 'rerun-results.json' in (rerun.get('run') or ''), rerun
report = next(s for s in steps if 'ShadowReportCommand' in (s.get('run') or ''))
cmd = report['run']
assert '--selective' in cmd and '--full' in cmd and '--out' in cmd, cmd
assert 'reference-status.json' in cmd, 'the report must require a complete reference'
assert report.get('continue-on-error') is True, 'report step must be fail-open'
not_measured = next(s for s in steps if s.get('name') == 'Mark the run as not measured')
assert 'exit 1' in (not_measured.get('run') or ''), not_measured
upload = [s for s in steps if 'upload-artifact' in (s.get('uses') or '')]
assert upload, 'no report artifact upload'
paths = str(upload[0].get('with', {}).get('path', ''))
for wanted in ('shadow-report.json', 'shadow-summary.txt', 'full-results.json',
               'execution-results.json'):
    assert wanted in paths, (wanted, paths)
PY
  else
    echo "  SHADOW YAML probe skipped (python3/yaml absent)"
    SKIPPED=1
    grep -q 'pull_request:' "$SHADOW_YML" \
      || { echo "  SHADOW pull_request trigger missing"; ok=0; }
    [ "$(grep -c 'timeout-minutes: 360' "$SHADOW_YML")" -ge 2 ] \
      || { echo "  SHADOW 360-minute timeout missing"; ok=0; }
    grep -q 'continue-on-error: true' "$SHADOW_YML" \
      || { echo "  SHADOW fail-open missing"; ok=0; }
    grep -q 'ShadowReportCommand' "$SHADOW_YML" \
      || { echo "  SHADOW CLI invocation missing"; ok=0; }
    grep -q 'concurrency:' "$SHADOW_YML" \
      || { echo "  SHADOW concurrency group missing"; ok=0; }
    grep -q 'name: shadow-validation-report' "$SHADOW_YML" \
      || { echo "  SHADOW report artifact upload missing"; ok=0; }
  fi

  # The reference converter on real XML fixtures.
  d="$(newtmp)"
  ref="$d/ref"
  mkdir -p "$ref/target/surefire-reports" "$ref/dspace-api/target/surefire-reports" \
    "$ref/dspace-api/target/failsafe-reports"
  cat > "$ref/target/surefire-reports/TEST-org.RootTest.xml" <<'XML'
<testsuite name="org.RootTest"><testcase classname="org.RootTest" name="ok" time="0.5"/></testsuite>
XML
  cat > "$ref/dspace-api/target/surefire-reports/TEST-org.dspace.PassingTest.xml" <<'XML'
<testsuite name="org.dspace.PassingTest">
  <testcase classname="org.dspace.PassingTest" name="a" time="0.25"/>
  <testcase classname="org.dspace.PassingTest" name="b" time="0.25"/>
</testsuite>
XML
  cat > "$ref/dspace-api/target/failsafe-reports/TEST-org.dspace.FooIT.xml" <<'XML'
<testsuite name="org.dspace.FooIT">
  <testcase classname="org.dspace.FooIT" name="fails" time="1.0">
    <failure message="boom">trace</failure>
  </testcase>
</testsuite>
XML
  printf '<testsuite><testcase' > "$ref/dspace-api/target/surefire-reports/TEST-truncated.xml"
  if python3 "$TG/shadow-reference.py" --root "$ref" \
       --out "$d/full.json" --status "$d/status.json" >/dev/null 2>&1; then
    python3 - "$d/full.json" "$d/status.json" <<'PY' || ok=0
import json, sys
rows = json.load(open(sys.argv[1]))
status = json.load(open(sys.argv[2]))
mods = {(r['module'], r['testClass']): r for r in rows}
assert ('.', 'org.RootTest') in mods, mods.keys()
assert mods[('dspace-api', 'org.dspace.PassingTest')]['state'] == 'DONE', mods
assert mods[('dspace-api', 'org.dspace.FooIT')]['state'] == 'FAILED', mods
assert mods[('dspace-api', 'org.dspace.FooIT')]['failureMessage'] == 'boom', mods
assert status['unparseableReports'], status
assert status['complete'] is False, status
PY
  else
    echo "  SHADOW reference converter fixture failed"; ok=0
  fi
  # A complete reference needs the reactor summary, every module's reports and
  # a parseable log; a SKIPPED module makes it incomplete.
  d="$(newtmp)"
  ref="$d/ref"
  mkdir -p "$ref/a/src/test/java" "$ref/a/target/surefire-reports" \
    "$ref/b/src/test/java" "$ref/b/target/surefire-reports"
  printf '<project><artifactId>parent</artifactId><modules><module>a</module><module>b</module></modules></project>\n' \
    > "$ref/pom.xml"
  printf '<project><artifactId>a</artifactId><name>Module A</name></project>\n' > "$ref/a/pom.xml"
  printf '<project><artifactId>b</artifactId><name>Module B</name></project>\n' > "$ref/b/pom.xml"
  printf '<testsuite name="ATest"><testcase classname="ATest" name="a" time="0.1"/></testsuite>\n' \
    > "$ref/a/target/surefire-reports/TEST-ATest.xml"
  printf '<testsuite name="BTest"><testcase classname="BTest" name="b" time="0.1"/></testsuite>\n' \
    > "$ref/b/target/surefire-reports/TEST-BTest.xml"
  cat > "$d/maven-ok.log" <<'LOG'
[INFO] Reactor Summary for parent:
[INFO]
[INFO] Module A ............................................... SUCCESS [  1.0 s]
[INFO] Module B ............................................... SUCCESS [  2.0 s]
[INFO] BUILD SUCCESS
LOG
  cat > "$d/maven-skipped.log" <<'LOG'
[INFO] Reactor Summary for parent:
[INFO]
[INFO] Module A ............................................... FAILURE [  1.0 s]
[INFO] Module B ............................................... SKIPPED [  2.0 s]
[INFO] BUILD FAILURE
LOG
  if python3 "$TG/shadow-reference.py" --root "$ref" --out "$d/ok.json" \
       --status "$d/ok-status.json" --maven-log "$d/maven-ok.log" --maven-exit 0 \
       >/dev/null 2>&1 \
     && python3 "$TG/shadow-reference.py" --root "$ref" --out "$d/skip.json" \
       --status "$d/skip-status.json" --maven-log "$d/maven-skipped.log" --maven-exit 1 \
       >/dev/null 2>&1 \
     && python3 - "$d/ok-status.json" "$d/skip-status.json" <<'PY'
import json, sys
ok = json.load(open(sys.argv[1]))
skipped = json.load(open(sys.argv[2]))
assert ok['complete'] is True, ok
assert ok['modulesWithReports'] == ['a', 'b'], ok
assert skipped['complete'] is False, skipped
assert skipped['skippedModules'] == ['b'], skipped
assert skipped['buildResult'] == 'FAILURE', skipped
PY
  then :; else
    echo "  SHADOW reactor completeness fixture failed"; ok=0
  fi

  if ! shadow_runtime_ok; then
    echo "  SHADOW executable probe skipped (javac, java or Jackson jars absent)"
    SKIPPED=1
  else
    cp="$(find_jar com/fasterxml/jackson/core/jackson-databind):$(find_jar com/fasterxml/jackson/core/jackson-core):$(find_jar com/fasterxml/jackson/core/jackson-annotations)"
    d="$(newtmp)"
    classes="$d/classes"
    mkdir -p "$classes"
    # shellcheck disable=SC2046 # fixture paths never contain spaces
    javac -cp "$cp" -d "$classes" \
      $(find "$TG/src/main/java/org/dspace/testgraph/scheduler" -name '*.java') \
      > "$d/javac.log" 2>&1 \
      || { echo "  SHADOW javac failed:"; sed 's/^/    /' "$d/javac.log"; ok=0; }
    cat > "$d/zero-selective.json" <<'JSON'
[{"module":"dspace-api","testClass":"org.dspace.A","state":"FAILED","exitCode":1,"durationMs":10,"failureMessage":"boom"},
 {"module":"dspace-api","testClass":"org.dspace.B","state":"DONE","exitCode":0,"durationMs":10,"failureMessage":null}]
JSON
    cp "$d/zero-selective.json" "$d/zero-full.json"
    cat > "$d/miss-selective.json" <<'JSON'
[{"module":"dspace-api","testClass":"org.dspace.A","state":"SKIPPED","exitCode":0,"durationMs":0,"failureMessage":null}]
JSON
    cat > "$d/miss-full.json" <<'JSON'
[{"module":"dspace-api","testClass":"org.dspace.A","state":"FAILED","exitCode":1,"durationMs":10,"failureMessage":"boom"}]
JSON
    cat > "$d/miss-rerun.json" <<'JSON'
[{"module":"dspace-api","testClass":"org.dspace.A","state":"FAILED","exitCode":1,"durationMs":10,"failureMessage":"boom"}]
JSON
    cat > "$d/flaky-tp-selective.json" <<'JSON'
[{"module":"dspace-api","testClass":"org.dspace.A","state":"FAILED","exitCode":1,"durationMs":10,"failureMessage":"boom"}]
JSON
    cp "$d/flaky-tp-selective.json" "$d/flaky-tp-full.json"
    cat > "$d/flaky-tp-rerun.json" <<'JSON'
[{"module":"dspace-api","testClass":"org.dspace.A","state":"DONE","exitCode":0,"durationMs":10,"failureMessage":null}]
JSON
    printf '[oops\n' > "$d/invalid.json"
    printf '{"dspace-api:org.dspace.A":"MISSED_DEPENDENCY"}\n' > "$d/causes.json"
    run_cli() {
      java -cp "$classes:$cp" org.dspace.testgraph.scheduler.ShadowReportCommand \
        "$@" > "$d/cli.out" 2> "$d/cli.err"
    }
    rc=0; run_cli --selective "$d/zero-selective.json" --full "$d/zero-full.json" \
      --commit a --out "$d/zero-report.json" --summary "$d/zero-summary.txt" || rc=$?
    if [ "$rc" -eq 0 ] \
       && grep -q '"zeroUnexplainedFalseNegatives":true' "$d/zero-report.json" \
       && grep -q 'publication: bound not met' "$d/zero-summary.txt"; then :; else
      echo "  SHADOW zero-FN fixture rc=$rc:"; sed 's/^/    /' "$d/cli.err"; ok=0
    fi
    rc=0; run_cli --selective "$d/miss-selective.json" --full "$d/miss-full.json" \
      --out "$d/miss-report.json" --summary "$d/miss-summary.txt" || rc=$?
    if [ "$rc" -eq 1 ] \
       && grep -q '"unexplainedFalseNegatives":1' "$d/miss-report.json"; then :; else
      echo "  SHADOW unexplained-FN fixture rc=$rc:"; sed 's/^/    /' "$d/cli.err"; ok=0
    fi
    rc=0; run_cli --selective "$d/miss-selective.json" --full "$d/miss-full.json" \
      --rerun "$d/miss-rerun.json" \
      --causes "$d/causes.json" \
      --out "$d/miss-dep-report.json" || rc=$?
    if [ "$rc" -eq 1 ] \
       && grep -q '"zeroMissedDependencyFalseNegatives":false' "$d/miss-dep-report.json"; then :; else
      echo "  SHADOW missed-dependency fixture rc=$rc (want 1):"; sed 's/^/    /' "$d/cli.err"; ok=0
    fi
    rc=0; run_cli --selective "$d/flaky-tp-selective.json" --full "$d/flaky-tp-full.json" \
      --rerun "$d/flaky-tp-rerun.json" --out "$d/flaky-tp-report.json" || rc=$?
    if [ "$rc" -eq 0 ] \
       && grep -q '"failureEvents":0' "$d/flaky-tp-report.json" \
       && grep -q '"flakyTruePositives":1' "$d/flaky-tp-report.json"; then :; else
      echo "  SHADOW flaky-TP fixture rc=$rc (want 0, failureEvents 0):"; \
        sed 's/^/    /' "$d/cli.err"; ok=0
    fi
    rc=0; run_cli --selective "$d/zero-selective.json" --full "$d/zero-full.json" \
      --out "$d/same.txt" --summary "$d/same.txt" || rc=$?
    if [ "$rc" -ne 2 ]; then
      echo "  SHADOW identical --out/--summary rc=$rc (want 2)"; ok=0
    fi
    rc=0; run_cli --selective "$d/zero-selective.json" --full "$d/zero-full.json" \
      --out "$d/zero-selective.json" || rc=$?
    if [ "$rc" -ne 2 ]; then
      echo "  SHADOW --out over an input rc=$rc (want 2)"; ok=0
    fi
    rc=0; run_cli --selective "$d/zero-selective.json" --full "$d/zero-full.json" \
      --commit b --out "$d/zero-report-b.json" >/dev/null 2>&1 || rc=$?
    rc=0; run_cli --aggregate "$d/zero-report.json" --aggregate "$d/zero-report-b.json" \
      --out "$d/aggregate.json" || rc=$?
    if [ "$rc" -eq 0 ] && grep -q '"replays":2' "$d/aggregate.json"; then :; else
      echo "  SHADOW aggregate fixture rc=$rc:"; sed 's/^/    /' "$d/cli.err"; ok=0
    fi
    rc=0; run_cli --selective "$d/invalid.json" --full "$d/zero-full.json" || rc=$?
    if [ "$rc" -ne 2 ]; then echo "  SHADOW invalid-input fixture rc=$rc (want 2)"; ok=0; fi

    # Mutation probe: the flaky-TP exclusion must be load-bearing for the
    # flaky-TP fixture (otherwise the fixture would pass on the bug).
    local mut
    for mut in tp fn; do
      cp -R "$TG/src/main/java" "$d/mut-$mut-src"
      if [ "$mut" = tp ]; then
        sed -i 's/caught += comparison.recallConfirmedFailures();/caught += comparison.confirmedFailures();/' \
          "$d/mut-$mut-src/org/dspace/testgraph/scheduler/ReplayHarness.java"
      else
        sed -i 's/int failureEvents = caught + total - flaky;/int failureEvents = caught + total;/' \
          "$d/mut-$mut-src/org/dspace/testgraph/scheduler/ReplayHarness.java"
      fi
      if javac -cp "$cp" -d "$d/mut-$mut-classes" \
           $(find "$d/mut-$mut-src" -name '*.java') > "$d/mut-$mut-javac.log" 2>&1; then
        rc=0
        if [ "$mut" = tp ]; then
          java -cp "$d/mut-$mut-classes:$cp" \
            org.dspace.testgraph.scheduler.ShadowReportCommand \
            --selective "$d/flaky-tp-selective.json" --full "$d/flaky-tp-full.json" \
            --rerun "$d/flaky-tp-rerun.json" --out "$d/mut-$mut.json" \
            >/dev/null 2>&1 || rc=$?
          if [ "$rc" -eq 0 ] && grep -q '"failureEvents":1' "$d/mut-$mut.json"; then
            :
          else
            echo "  SHADOW mutation $mut survived the flaky-TP fixture (rc=$rc)"; ok=0
          fi
        else
          java -cp "$d/mut-$mut-classes:$cp" \
            org.dspace.testgraph.scheduler.ShadowReportCommand \
            --selective "$d/miss-selective.json" --full "$d/miss-full.json" \
            --rerun "$d/flaky-tp-rerun.json" --out "$d/mut-$mut.json" \
            >/dev/null 2>&1 || rc=$?
          if [ "$rc" -eq 2 ]; then
            :
          else
            echo "  SHADOW mutation $mut survived the flaky-FN invariant (rc=$rc)"; ok=0
          fi
        fi
      else
        echo "  SHADOW mutation $mut did not compile:"; \
          sed 's/^/    /' "$d/mut-$mut-javac.log"; ok=0
      fi
    done
  fi

  if [ "$ok" -eq 1 ]; then pass "SHADOW replay report CLI, converter and workflow gating"
  else fail "SHADOW replay report CLI, converter and workflow gating"; fi
}

shadow
s1
g6

# Index provenance/versioning probes (format gate, aggregate provenance,
# affected.sh exit-3 handling). Needs sqlite3 and the test-graph runtime jars;
# skip loudly when they are unavailable (the same guard as G6 uses).
m2="${M2:-$HOME/.m2/repository}"
idx_jars=1
for j in org/jacoco/org.jacoco.core org/ow2/asm/asm org/ow2/asm/asm-tree \
         org/ow2/asm/asm-commons org/xerial/sqlite-jdbc; do
  [ -n "$(find "$m2/$j" -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | head -1)" ] \
    || idx_jars=0
done
if ! command -v sqlite3 >/dev/null 2>&1 || [ "$idx_jars" -eq 0 ]; then
  echo "SKIP: index provenance probes (sqlite3 or test-graph runtime jars unavailable)"
  SKIPPED=1
else
  bash "$TG/tests/run-index-checks.sh"
  idx_rc=$?
  if [ "$idx_rc" -eq 0 ]; then
    pass "index provenance/versioning probes"
  elif [ "$idx_rc" -eq 77 ]; then
    # 77 = the suite ran but a fixture was skipped (e.g. no javac): report the
    # skip instead of turning it into a green PASS.
    echo "SKIP: index provenance probes (a fixture tool is unavailable)"
    SKIPPED=1
  else
    fail "index provenance/versioning probes"
  fi
fi

# Independent Spring-annotation probes (MF-01). Same runtime as the index
# probes plus the JaCoCo agent runtime jar: the fixture tests really execute
# under the agent. Missing prerequisites skip the suite; a run that starts and
# fails is a failure.
spring_agent=0
[ -n "$(find "$m2/org/jacoco/org.jacoco.agent" -name 'org.jacoco.agent-*-runtime.jar' 2>/dev/null | head -1)" ] \
  && spring_agent=1
if ! tg_runtime_ok || [ "$spring_agent" -eq 0 ]; then
  echo "SKIP: spring annotation probes (javac, test-graph runtime or JaCoCo agent jars unavailable)"
  SKIPPED=1
else
  if bash "$TG/tests/run-spring-annotation-checks.sh"; then
    pass "spring annotation impact probes"
  else
    fail "spring annotation impact probes"
  fi
fi

# Module identity probes (SPEC §4.2-TM / M1 L105). Same runtime as the index
# probes; exit 77 means a fixture was skipped, so it is reported as a skip and
# never as a green PASS.
if ! command -v sqlite3 >/dev/null 2>&1 || ! tg_runtime_ok; then
  echo "SKIP: module identity probes (sqlite3 or test-graph runtime unavailable)"
  SKIPPED=1
else
  bash "$TG/tests/run-module-identity-checks.sh"
  mod_rc=$?
  if [ "$mod_rc" -eq 0 ]; then
    pass "module identity probes"
  elif [ "$mod_rc" -eq 77 ]; then
    echo "SKIP: module identity probes (a fixture tool is unavailable)"
    SKIPPED=1
  else
    fail "module identity probes"
  fi
fi

# Plan-path CI wiring (M6 L417/L418, MF-19 history persistence): static checks
# over test-affected.yml.
if bash "$TG/tests/run-plan-ci-checks.sh"; then
  pass "plan path CI wiring"
else
  fail "plan path CI wiring"
fi

# Shadow validation workflow contract (MF-20): static checks over
# shadow-validation.yml.
if bash "$TG/tests/run-shadow-workflow-checks.sh"; then
  pass "shadow validation workflow contract"
else
  fail "shadow validation workflow contract"
fi

if [ "$FAIL" -eq 0 ]; then
  # A skip keeps exit 0 but changes the wording: callers must be able to tell
  # "everything ran and passed" from "what could run passed".
  if [ "$SKIPPED" -ne 0 ]; then
    echo "ALL LOCAL CHECKS PASSED WITH SKIPS"
  else
    echo "ALL LOCAL CHECKS PASSED"
  fi
else
  echo "LOCAL CHECKS FAILED" >&2
fi
exit "$FAIL"
