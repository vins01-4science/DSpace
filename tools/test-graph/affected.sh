#!/usr/bin/env bash
# affected.sh — given the baseline impact index and a git diff (base...head),
# compute the tests that must be re-run, split into unit vs integration tests.
#
# Output (written to --out <dir>, default target/test-graph/affected):
#   ut.csv      comma-separated simple UT class names (backward compatible)
#   it.csv      comma-separated simple IT class names (backward compatible)
#   ut-fqcn.csv comma-separated fully-qualified UT class names
#   it-fqcn.csv comma-separated fully-qualified IT class names
#
# The FQCN files exist because the per-class report assertion downstream matches
# TEST-<fqcn>.xml: a simple name can be satisfied by a same-named class from
# another module. UT/IT classification always uses the simple name (IT*, *IT,
# *ITCase -> IT), so the two pairs stay consistent.
#
# Usage:
#   tools/test-graph/affected.sh --db <index.sqlite> --base <sha> [--union-base <sha>]
#                               [--head <sha>] [--out <dir>]
#
# --base is the range the selection starts from; --union-base adds a second
# range and the two file lists (and patches fed to refine) are unioned. The PR
# gate passes built-from and the PR base: a PR that reverts a commit landed
# between them is only visible from the PR base, so neither range alone is a
# superset.
#
# Non-Spring XML config changes are routed through `refine --configfile` for method-level
# precision (refine reads the per-class line coverage straight from the index; when the index
# has no coverage it degrades to the class-level `impacted --configfile` set). No per-test
# .exec dir or compiled classes dir are needed.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$REPO"

DB=""
BASE=""
UNION_BASE=""
HEAD="HEAD"
OUT_DIR="$REPO/target/test-graph/affected"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --db)   DB="$2"; shift 2 ;;
    --base) BASE="$2"; shift 2 ;;
    --union-base) UNION_BASE="$2"; shift 2 ;;
    --head) HEAD="$2"; shift 2 ;;
    --out)  OUT_DIR="$2"; shift 2 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$DB" || -z "$BASE" ]]; then
  echo "Usage: affected.sh --db <index> --base <sha> [--union-base <sha>] [--head <sha>] [--out <dir>]" >&2
  exit 2
fi

TG="$REPO/tools/test-graph/run.sh"
mkdir -p "$OUT_DIR"
# One marker per run: every lookup that cannot trust the index APPENDS its
# reason here, and the workflow consumes the file to force the full reactor.
rm -f "$OUT_DIR/force_full"

# The three-dot diff below already diffs from the merge-base, so a PR whose base
# branch advanced after the fork point (a normal stale PR) is handled correctly.
# Only unrelated histories are an error; a moved base tip is a loud warning, not
# a hard failure (failing here turned every stale PR red — round-2 finding).
# Resolve the base first: comparing the merge-base with the raw ref made a
# symbolic base (HEAD~1) look like a moved tip.
#
# --base may also be the index's built-from commit instead of the PR base (M6
# provenance, SPEC 13.1): test-affected.yml passes it only after verifying it is
# 40-hex and an ancestor of both HEAD and the PR base. Three-dot then
# degenerates to built-from..HEAD (the merge-base IS built-from), the
# "everything since the index was built" range the selection needs; the warning
# above cannot fire for it. --union-base carries the PR base alongside it: the
# two ranges are unioned (see below) because a PR that reverts a commit landed
# between built-from and the base is visible only from the base.
# --no-renames/ADMRT semantics are identical for either base.
BASE_SHA="$(git rev-parse --verify --quiet "$BASE^{commit}")" || {
  echo "!! --base $BASE does not resolve to a commit" >&2
  exit 1
}
MB="$(git merge-base "$BASE_SHA" "$HEAD" 2>/dev/null)" || {
  echo "!! --base $BASE and --head $HEAD have no common ancestor — refusing to diff" >&2
  exit 1
}
if [ "$MB" != "$BASE_SHA" ]; then
  echo "!! note: --base $BASE is not an ancestor of --head $HEAD (baseline tip moved); diffing from merge-base $MB" >&2
fi
# Second range (the PR base, M6 provenance): resolved like --base, then the two
# diffs are UNIONED. A PR reverting a commit that landed between built-from and
# the PR base shows nothing in built-from...HEAD (both trees match) but does show
# in base...HEAD, so neither range is a superset of the other. Identical bases
# collapse to one range.
UNION_BASE_SHA=""
if [ -n "$UNION_BASE" ]; then
  UNION_BASE_SHA="$(git rev-parse --verify --quiet "$UNION_BASE^{commit}")" || {
    echo "!! --union-base $UNION_BASE does not resolve to a commit" >&2
    exit 1
  }
  [ "$UNION_BASE_SHA" = "$BASE_SHA" ] && UNION_BASE_SHA=""
fi
# --no-renames: a rename emits BOTH the deleted old path and the added new path,
# so a guarded file moved out of its prefix stays visible. T: a typechange
# (regular file -> symlink) is a real content change and must be listed.
if ! DIFF_LIST="$(git diff --no-renames --name-only --diff-filter=ADMRT "$BASE...$HEAD" 2>&1)"; then
  echo "!! git diff $BASE...$HEAD failed: $DIFF_LIST" >&2
  exit 1
fi
if [ -n "$UNION_BASE_SHA" ]; then
  if ! UNION_LIST="$(git diff --no-renames --name-only --diff-filter=ADMRT "$UNION_BASE_SHA...$HEAD" 2>&1)"; then
    echo "!! git diff $UNION_BASE_SHA...$HEAD failed: $UNION_LIST" >&2
    exit 1
  fi
  # Deduplicated union: a path listed by either range is analyzed exactly once.
  DIFF_LIST="$(printf '%s\n%s\n' "$DIFF_LIST" "$UNION_LIST" | sed '/^[[:space:]]*$/d' | LC_ALL=C sort -u)"
fi
mapfile -t FILES <<< "$DIFF_LIST"

is_java_src()  { [[ "$1" == */src/main/java/*.java || "$1" == */src/test/java/*.java ]]; }
is_test_file() { [[ "$1" == */src/test/java/*.java ]]; }
is_cfg()       { [[ "$1" == *.cfg || "$1" == *.properties || "$1" == *.yml || "$1" == *.yaml ]]; }
is_bean_xml()  { [[ "$1" == */spring/*.xml || "$1" == *-services.xml || "$1" == *-beans.xml ]]; }

class_from_file() {
  local rel
  rel="$(echo "$1" | sed -E 's#.*/src/(main|test)/java/##; s#\.java$##')"
  echo "${rel//\//.}"
}
is_it_class() {
  [[ "$1" == IT* || "$1" == *IT || "$1" == *ITCase ]]
}

declare -A ALL=()
# Changed/added test files are tracked by their bare FQCN: the tool emits
# `Class.method`, but a changed test's own class has no method attached, so it
# must NOT go through the method-stripping below (F3: stripping the last segment
# of a bare FQCN reduced `...NewFeatureTest` to its package and the new test
# never ran). A file may also appear in ALL via the lookup; LC_ALL=C sort -u dedupes.
declare -A TESTFILE=()
# Every changed/added Java class (main or test), used only for the reflection
# safety net below (ASM phase 0): a changed class that is a reflection hub — or a
# name passed to Class.forName / loadClass / ServiceLoader — must fail closed.
declare -a CHANGED_CLASSES=()
HAVE_JAVA=0
ERR_LOG="$OUT_DIR/impacted.err"
: > "$ERR_LOG"

impacted_for() { # args... -> feed stdout into the caller's read loop
  # S9: a tool that exits non-zero WITHOUT writing to stderr must not be treated as an
  # empty affected set. Record the failure IN $ERR_LOG — file-based, so it survives the
  # caller's process-substitution subshell — and let the guard after the loops fail loud.
  # Exit 3 means "index format unsupported", not "tool crashed": the set cannot be
  # trusted, so append a force_full reason (also file-based) and keep going. Its stderr
  # is routed to the marker, never to $ERR_LOG, or the guard below would turn it into a
  # hard failure. Any other non-zero code stays a hard error through $ERR_LOG.
  local rc=0 errf="$OUT_DIR/.lookup.err"
  "$TG" "$@" 2>"$errf" || rc=$?
  if [ "$rc" -eq 3 ]; then
    {
      echo "index lookup unusable: $TG $* (exit 3, unsupported index format)"
      sed -n '1,5p' "$errf"
    } >>"$OUT_DIR/force_full"
    echo "!! $TG $* exited 3 (unsupported index format) -> forcing full reactor" >&2
  else
    # Deliberately unchanged: ANY stderr from a lookup, even one that exits 0,
    # means the tool is unhappy and the affected set may be incomplete, so it
    # stays a hard error. Only exit 3 above is exempt (it has its own marker).
    cat "$errf" >>"$ERR_LOG"
    if [ "$rc" -ne 0 ]; then
      echo "!! $TG $* FAILED (exit $rc)" >>"$ERR_LOG"
      echo "!! $TG $* FAILED (exit $rc, see $ERR_LOG)" >&2
    fi
  fi
  rm -f "$errf"
}

BAD_LINES=0
add_line() { # accept only class / class.method tokens; anything else = tool misbehavior
  local t="$1"
  [[ -z "$t" ]] && return 0
  if [[ "$t" =~ ^[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z0-9_$]+)*$ ]]; then
    ALL["$t"]=1
  else
    echo "!! ignoring non-test line from test-graph tool: '$t'" >&2
    BAD_LINES=1
  fi
}

for f in "${FILES[@]:-}"; do
  [[ -z "$f" ]] && continue
  if is_java_src "$f"; then
    HAVE_JAVA=1
    CHANGED_CLASSES+=("$(class_from_file "$f")")
    if is_test_file "$f"; then
      TESTFILE["$(class_from_file "$f")"]=1   # bare FQCN, no method
    fi
  elif is_cfg "$f"; then
    while IFS= read -r t; do
      add_line "$t"
    done < <(impacted_for impacted --csv --db "$DB" --configfile "$REPO/$f")
  elif is_bean_xml "$f"; then
    while IFS= read -r t; do
      add_line "$t"
    done < <(impacted_for impacted --csv --db "$DB" --beanfile "$REPO/$f")
  elif [[ "$f" == *.xml ]]; then
    # non-spring XML metadata/form config (submission-forms.xml, item-submission.xml,
    # dspace/config/registries/*.xml) — mapped to tests via the curated consumer-class map.
    # Method-level `refine --configfile` reads line coverage straight from the index and
    # degrades to the class-level `impacted --configfile` set when coverage is absent.
    while IFS= read -r t; do
      add_line "$t"
    done < <(impacted_for refine --csv --db "$DB" --configfile "$REPO/$f" \
                    --base "$BASE" --head "$HEAD")
  elif [[ "${f,,}" == *.sql ]]; then
    # A SQL migration changes the persisted schema every integration test runs
    # against. The touched-module fallback can under-select: a migration in
    # dspace-api can break ITs in dspace-server-webapp, which never appears in
    # the diff. Fail closed: append one reason per changed .sql file (the
    # marker is append-only and consumed by test-affected.yml/merge-patch.yml).
    # Case-insensitive on purpose: UP.SQL / V2__Migrate.SQL are migrations too.
    echo "sql migration changed: $f -> forcing full reactor" >> "$OUT_DIR/force_full"
  fi
done

# Method-level refinement (ASM phase 3). A single `refine` call over the whole diff
# replaces the per-file class-level `impacted --file` lookups: refine starts from the
# same class-level impacted union and narrows it to the tests that actually cover the
# changed lines (cov_data in the index). It degrades to the class-level union when
# coverage is absent, and falls back to that union only when line narrowing empties the
# set. It can still drop a class-level candidate if a non-empty narrowed subset omits a
# test that a semantics-modifying change would break (G4); the union is the floor, not a
# guarantee. One call (not one per file) also avoids re-reading the whole diff N times.
if [ "$HAVE_JAVA" -eq 1 ]; then
  DIFF_PATCH="$OUT_DIR/diff.patch"
  git diff --no-renames --diff-filter=ADMRT "$BASE...$HEAD" > "$DIFF_PATCH"
  # Both ranges must reach refine: parseDiff accumulates hunks per path, so the
  # concatenated patch is the union of the changed lines (a revert is only in
  # the second one).
  if [ -n "$UNION_BASE_SHA" ]; then
    git diff --no-renames --diff-filter=ADMRT "$UNION_BASE_SHA...$HEAD" >> "$DIFF_PATCH"
  fi
  while IFS= read -r t; do
    add_line "$t"
  done < <(impacted_for refine --csv --db "$DB" --diff "$DIFF_PATCH")
  rm -f "$DIFF_PATCH"
fi

# Reflection resolution (ASM phase 0/1). Static class references cannot see
# Class.forName / ClassLoader.loadClass / ServiceLoader / reflection. Phase 1
# resolves the statically-known edges instead of blanket-failing-closed:
#   - a changed class that names a constant forName/loadClass target is a call-site
#     owner, and we run the owners' tests for a changed constant target (reverse edge);
#   - a changed class owning a non-constant / ServiceLoader / newInstance / reflect
#     site is genuinely unresolvable, so it leaves a `force_full` marker.
# An index built before reflection_sites existed (exit 3) also forces the full
# reactor. Uses a SEPARATE stderr file so the rc=3 diagnostic does not trip ERR_LOG.
# force_full is NOT cleared here: earlier exit-3 lookups may already have appended
# their reason, and this block only ever adds to the marker.
if [ -f "$DB" ] && [ "${#CHANGED_CLASSES[@]}" -gt 0 ]; then
  REF_ERR="$OUT_DIR/reflection.err"; : > "$REF_ERR"
  REF_RC=0
  printf '%s\n' "${CHANGED_CLASSES[@]}" \
    | "$TG" reflection-resolve --db "$DB" >"$OUT_DIR/reflection_plan.txt" 2>"$REF_ERR" || REF_RC=$?
  if [ "$REF_RC" -eq 3 ]; then
    # Exit 3 has two meanings: unsupported index format, or a missing
    # reflection model. The tool's first stderr line tells them apart; keep it
    # in the marker instead of always blaming the reflection model.
    REF_CAUSE="$(sed -n '1p' "$REF_ERR")"
    case "$REF_CAUSE" in
      *format_version*) REF_WHY="baseline index format is unsupported" ;;
      *)                REF_WHY="baseline index predates reflection_sites" ;;
    esac
    echo "reflection safety net: $REF_WHY (${REF_CAUSE:-exit 3}) -> forcing full reactor" >> "$OUT_DIR/force_full"
  elif [ "$REF_RC" -ne 0 ]; then
    echo "!! reflection-resolve failed (rc=$REF_RC):" >&2
    sed -n '1,10p' "$REF_ERR" >&2
    exit 1
  elif grep -q $'^dynamic\t' "$OUT_DIR/reflection_plan.txt" 2>/dev/null; then
    {
      echo "reflection safety net: changed class owns an unresolvable reflection site"
      grep $'^dynamic\t' "$OUT_DIR/reflection_plan.txt"
    } >> "$OUT_DIR/force_full"
  else
    # Resolved reverse edges: run the tests of the callers that name the changed target.
    while IFS=$'\t' read -r verb cls; do
      [ "$verb" = "resolve" ] || continue
      [ -n "$cls" ] || continue
      while IFS= read -r t; do add_line "$t"; done \
        < <(impacted_for impacted --csv --db "$DB" --file "$cls")
    done < "$OUT_DIR/reflection_plan.txt"
  fi
  rm -f "$OUT_DIR/reflection_plan.txt" "$REF_ERR"
fi

# Spring name-keyed lookups: a changed class may be resolved only through a string
# bean id (getBean("...")) that the static graph cannot see. `impacted --bean
# <FQCN>` resolves id -> declared bean_type from bean_decls, selecting those tests
# even when no class references it by type. Conservative: only ever adds tests.
if [ -f "$DB" ]; then
  for cls in "${CHANGED_CLASSES[@]:-}"; do
    [ -n "$cls" ] || continue
    while IFS= read -r t; do add_line "$t"; done \
      < <(impacted_for impacted --csv --db "$DB" --bean "$cls")
  done
fi

if [ -s "$ERR_LOG" ]; then
  echo "!! test-graph tool emitted errors during impacted lookup (starting with):" >&2
  sed -n '1,10p' "$ERR_LOG" >&2
  echo "!! refusing to emit a possibly incomplete affected set" >&2
  exit 1
fi
if [ "$BAD_LINES" -ne 0 ]; then
  echo "!! test-graph tool emitted non-test output — affected set is not trustworthy" >&2
  exit 1
fi
# An empty affected set is only allowed when the index was trustworthy. When any
# lookup exited 3 the selection above may be empty by construction, so surface the
# force_full marker (written by the workflow consumer) instead of a silent empty set.
if [ -s "$OUT_DIR/force_full" ]; then
  echo "!! forcing full reactor; reasons in $OUT_DIR/force_full:" >&2
  sed -n '1,5p' "$OUT_DIR/force_full" >&2
fi

UT=()
IT=()
UT_FQCN=()
IT_FQCN=()
# add_class <FQCN>: record one class in BOTH the simple-name and the FQCN
# sets, classified by its simple name (IT*, *IT, *ITCase -> IT). It never
# strips a segment: each caller decides whether its input is Class.method or
# a bare FQCN, so a class name can never be mistaken for a method.
add_class() {
  local fqcn="$1" simple="${1##*.}"
  if is_it_class "$simple"; then
    IT+=("$simple"); IT_FQCN+=("$fqcn")
  else
    UT+=("$simple"); UT_FQCN+=("$fqcn")
  fi
}
# add_lookup_line <token>: test-graph lookup output. Per-test coverage keys are
# Class.method__<digits> (PerTestCoverage.execFileName) and DSpace test methods
# can start uppercase (e.g. CollectionHarvestSettingsControllerIT.GetThing__1),
# so the __N suffix identifies the method segment regardless of case. Legacy
# Class.method keys without __N still strip when the method starts lowercase.
# A bare class or nested class stays whole: stripping it would reduce the class
# to its package and the test would silently never run (F3). Ambiguity is
# resolved toward keeping the token, never toward losing a test.
add_lookup_line() {
  local t="$1" last="${1##*.}"
  if [[ "$t" == *.* && "$last" =~ __[0-9]+$ ]]; then
    add_class "${t%.*}"
  elif [[ "$t" == *.* && "$last" =~ ^[a-z] ]]; then
    add_class "${t%.*}"
  else
    add_class "$t"
  fi
}
# Changed test files are bare FQCNs and must NEVER be stripped (F3): they go
# through add_class directly, not through add_lookup_line.
for t in "${!ALL[@]}";      do add_lookup_line "$t"; done
for c in "${!TESTFILE[@]}"; do add_class "$c";       done

: > "$OUT_DIR/ut.csv"
: > "$OUT_DIR/it.csv"
: > "$OUT_DIR/ut-fqcn.csv"
: > "$OUT_DIR/it-fqcn.csv"
if ((${#UT[@]}));      then printf '%s\n' "${UT[@]}"      | LC_ALL=C sort -u | paste -sd, - > "$OUT_DIR/ut.csv";      fi
if ((${#IT[@]}));      then printf '%s\n' "${IT[@]}"      | LC_ALL=C sort -u | paste -sd, - > "$OUT_DIR/it.csv";      fi
if ((${#UT_FQCN[@]})); then printf '%s\n' "${UT_FQCN[@]}" | LC_ALL=C sort -u | paste -sd, - > "$OUT_DIR/ut-fqcn.csv"; fi
if ((${#IT_FQCN[@]})); then printf '%s\n' "${IT_FQCN[@]}" | LC_ALL=C sort -u | paste -sd, - > "$OUT_DIR/it-fqcn.csv"; fi

echo "affected: ${#ALL[@]} tests (UT=$(< "$OUT_DIR/ut.csv" tr ',' '\n' | grep -c .) IT=$(< "$OUT_DIR/it.csv" tr ',' '\n' | grep -c .))"
echo "  UT_CSV : $(cat "$OUT_DIR/ut.csv")"
echo "  IT_CSV : $(cat "$OUT_DIR/it.csv")"
