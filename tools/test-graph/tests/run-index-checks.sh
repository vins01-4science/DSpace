#!/usr/bin/env bash
# Index provenance/versioning probes for the test-graph tool.
#
# Covers the format contract:
#   - build/aggregate stamp meta.format_version=1, source_commit, content_hash
#     and PRAGMA user_version=1;
#   - every consumer (impacted, refine, validate, aggregate inputs) rejects a
#     legacy or mismatched index with exit code 3 (distinct from 1=error, 2=usage);
#   - aggregate refuses mixed input formats, recomputes content_hash and reports
#     source_commit only when all inputs agree ("mixed" otherwise);
#   - affected.sh turns an exit-3 lookup into a force_full marker instead of a
#     silent empty selection.
#
# Cross-module probe (section 11) precision limits, by design: the class-level
# coverage marker can KEEP a cross-module test but cannot narrow it to the
# changed method (line detail was never analyzed in that module); project
# packages are discovered from the sibling modules' sources, falling back to
# org.dspace. when no source tree is visible (the filter is then conservative,
# never narrower); string/reflection wiring still relies on affected.sh's
# bean/reflection fallbacks. Section 12 pins aggregate's coverage-merge rule.
#
# Exit codes: 0 all checks ran and passed, 1 failures, 77 no failures but a
# suite was skipped (missing sqlite3/javac/jacoco) so a caller cannot mistake a
# skip for a pass. CI stays green on 77.
#
# Usage: bash tools/test-graph/tests/run-index-checks.sh
set -uo pipefail

REPO="$(cd "$(dirname "$0")/../../.." && pwd)"
TG="$REPO/tools/test-graph/run.sh"
AFFECTED="$REPO/tools/test-graph/affected.sh"

if ! command -v sqlite3 >/dev/null 2>&1; then
  echo "SKIP: sqlite3 CLI not available"
  exit 77
fi

TMP="$(mktemp -d "${TMPDIR:-/tmp}/tg-index-checks.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

PASS=0
FAILN=0
SKIPPED=0
ok() { PASS=$((PASS + 1)); printf 'PASS %s\n' "$1"; }
no() {
  FAILN=$((FAILN + 1))
  printf 'FAIL %s\n' "$1"
  [ -n "${2:-}" ] && printf '     %s\n' "$2"
}
expect_rc() { # name want got
  if [ "$3" -eq "$2" ]; then ok "$1 (rc=$3)"; else no "$1" "want rc=$2, got rc=$3"; fi
}
expect_eq() { # name want got
  if [ "$2" = "$3" ]; then ok "$1"; else no "$1" "want '$2', got '$3'"; fi
}
expect_nonempty() { # name value
  if [ -n "$2" ]; then ok "$1"; else no "$1" "empty value"; fi
}
expect_contains() { # name needle haystack
  case "$3" in
    *"$2"*) ok "$1" ;;
    *) no "$1" "missing '$2' in: $(printf '%s' "$3" | head -c 240)" ;;
  esac
}
expect_not_contains() { # name needle haystack
  case "$3" in
    *"$2"*) no "$1" "unexpected '$2' in: $(printf '%s' "$3" | head -c 240)" ;;
    *) ok "$1" ;;
  esac
}

# run <cmd...>: capture stdout/stderr, leave the exit code in RC.
RC=0
run() {
  RC=0
  "$@" >"$TMP/out" 2>"$TMP/err" || RC=$?
}
OUT() { cat "$TMP/out"; }
ERR() { cat "$TMP/err"; }

q() { sqlite3 "$1" "$2"; }

# mkblob <varint...>: hex of a deflated cov_data payload, using the same
# varint + zlib encoding as TestGraph.encodeCoverage. Only the JDK is needed.
mkblob() {
  local src="$TMP/Blob.java"
  if [ ! -f "$src" ]; then
    cat >"$src" <<'JAVA'
import java.io.ByteArrayOutputStream;
import java.util.zip.Deflater;

public class Blob {
    public static void main(String[] a) {
        byte[] raw = new byte[a.length];
        for (int i = 0; i < a.length; i++) raw[i] = (byte) Integer.parseInt(a[i]);
        Deflater d = new Deflater();
        d.setInput(raw);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        while (!d.finished()) o.write(buf, 0, d.deflate(buf));
        StringBuilder sb = new StringBuilder();
        for (byte b : o.toByteArray()) sb.append(String.format("%02x", b));
        System.out.print(sb);
    }
}
JAVA
  fi
  java "$src" "$@"
}

# make_index <file> <legacy|1|2> [source_commit] [extra_sql]
# A minimal but structurally complete index. `legacy` omits the meta table,
# exactly like an index produced before format_version existed.
make_index() {
  local f="$1" ver="$2" commit="${3:-unknown}" extra="${4:-}"
  sqlite3 "$f" <<SQL
CREATE TABLE class_refs(from_c TEXT,to_c TEXT,kind TEXT);
CREATE TABLE cov_test(id INTEGER PRIMARY KEY,name TEXT);
CREATE TABLE cov_class(id INTEGER PRIMARY KEY,name TEXT);
CREATE TABLE cov_data(class_id INTEGER PRIMARY KEY,blob BLOB);
CREATE TABLE property_refs(from_c TEXT,key TEXT,kind TEXT);
CREATE TABLE bean_refs(from_c TEXT,ref TEXT,kind TEXT);
CREATE TABLE config_keys(file TEXT,key TEXT);
CREATE TABLE bean_decls(file TEXT,bean_type TEXT,bean_id TEXT);
CREATE TABLE property_impact(key TEXT,test TEXT);
CREATE TABLE config_consumers(file TEXT,class TEXT);
$extra
SQL
  if [ "$ver" != "legacy" ]; then
    sqlite3 "$f" "CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
      INSERT INTO meta VALUES('format_version','$ver');
      INSERT INTO meta VALUES('source_commit','$commit');
      PRAGMA user_version=$ver;"
  fi
}

build_fresh() { # <db> [source_commit]
  local db="$1" commit="${2:-}"
  local mod="$TMP/mod"
  mkdir -p "$mod"
  : >"$mod/edges.tsv"
  local args=(build --module "$mod" --edges "$mod/edges.tsv" --db "$db")
  [ -n "$commit" ] && args+=(--source-commit "$commit")
  run "$TG" "${args[@]}"
}

# A tiny diff that parseDiff maps to org.dspace.Foo.
cat >"$TMP/foo.diff" <<'DIFF'
diff --git a/dspace-api/src/main/java/org/dspace/Foo.java b/dspace-api/src/main/java/org/dspace/Foo.java
--- a/dspace-api/src/main/java/org/dspace/Foo.java
+++ b/dspace-api/src/main/java/org/dspace/Foo.java
@@ -1,1 +1,2 @@
 public class Foo {
+    void added() {}
DIFF

# ---------------------------------------------------------------------------
# 1. build stamps provenance + version
# ---------------------------------------------------------------------------
build_fresh "$TMP/fresh.sqlite" abc123
expect_rc "build succeeds" 0 "$RC"
expect_eq "build meta.format_version" "1" "$(q "$TMP/fresh.sqlite" "SELECT v FROM meta WHERE k='format_version'")"
expect_eq "build meta.source_commit" "abc123" "$(q "$TMP/fresh.sqlite" "SELECT v FROM meta WHERE k='source_commit'")"
expect_nonempty "build meta.content_hash" "$(q "$TMP/fresh.sqlite" "SELECT v FROM meta WHERE k='content_hash'")"
expect_eq "build PRAGMA user_version" "1" "$(q "$TMP/fresh.sqlite" "PRAGMA user_version")"

build_fresh "$TMP/fresh-no-commit.sqlite"
expect_rc "build without --source-commit succeeds" 0 "$RC"
expect_eq "build default source_commit" "unknown" "$(q "$TMP/fresh-no-commit.sqlite" "SELECT v FROM meta WHERE k='source_commit'")"

# ---------------------------------------------------------------------------
# 2. fresh index accepted by consumers
# ---------------------------------------------------------------------------
run "$TG" impacted --db "$TMP/fresh.sqlite" --property some.key
expect_rc "impacted accepts fresh index" 0 "$RC"
run "$TG" refine --csv --db "$TMP/fresh.sqlite" --diff "$TMP/foo.diff"
expect_rc "refine accepts fresh index" 0 "$RC"

# ---------------------------------------------------------------------------
# 3. legacy index (no meta) rejected with exit 3
# ---------------------------------------------------------------------------
make_index "$TMP/legacy.sqlite" legacy
run "$TG" impacted --db "$TMP/legacy.sqlite" --property some.key
expect_rc "impacted rejects legacy index" 3 "$RC"
expect_contains "impacted legacy stderr is clear" "format_version" "$(ERR)"

run "$TG" refine --csv --db "$TMP/legacy.sqlite" --diff "$TMP/foo.diff"
expect_rc "refine rejects legacy index" 3 "$RC"

run "$TG" validate --module "$TMP/mod" --db "$TMP/legacy.sqlite"
expect_rc "validate rejects legacy index" 3 "$RC"

# ---------------------------------------------------------------------------
# 4. mismatched format version rejected
# ---------------------------------------------------------------------------
make_index "$TMP/v2.sqlite" 2
run "$TG" impacted --db "$TMP/v2.sqlite" --property some.key
expect_rc "impacted rejects format_version=2" 3 "$RC"
expect_contains "impacted mismatch stderr names the version" "format_version" "$(ERR)"

# ---------------------------------------------------------------------------
# 5. aggregate: mixed formats refused, fresh inputs accepted
# ---------------------------------------------------------------------------
make_index "$TMP/v1a.sqlite" 1 aaa "INSERT INTO cov_test VALUES(0,'org.x.ATest');"
make_index "$TMP/v1b.sqlite" 1 bbb "INSERT INTO cov_test VALUES(0,'org.x.BTest');"

run "$TG" aggregate --out "$TMP/mixed.sqlite" --db "$TMP/v1a.sqlite" --db2 "$TMP/v2.sqlite"
expect_rc "aggregate refuses mixed formats" 3 "$RC"
expect_contains "aggregate mixed stderr explains" "format" "$(ERR)"

run "$TG" aggregate --out "$TMP/mixed-legacy.sqlite" --db "$TMP/v1a.sqlite" --db2 "$TMP/legacy.sqlite"
expect_rc "aggregate refuses legacy input" 3 "$RC"

run "$TG" aggregate --out "$TMP/agg.sqlite" --db "$TMP/v1a.sqlite" --db2 "$TMP/v1b.sqlite"
expect_rc "aggregate accepts v1 inputs" 0 "$RC"
expect_eq "aggregate meta.format_version" "1" "$(q "$TMP/agg.sqlite" "SELECT v FROM meta WHERE k='format_version'")"
expect_eq "aggregate PRAGMA user_version" "1" "$(q "$TMP/agg.sqlite" "PRAGMA user_version")"
expect_nonempty "aggregate meta.content_hash" "$(q "$TMP/agg.sqlite" "SELECT v FROM meta WHERE k='content_hash'")"
expect_eq "aggregate source_commit mixed when inputs disagree" "mixed" "$(q "$TMP/agg.sqlite" "SELECT v FROM meta WHERE k='source_commit'")"

make_index "$TMP/v1c.sqlite" 1 aaa "INSERT INTO cov_test VALUES(0,'org.x.CTest');"
run "$TG" aggregate --out "$TMP/agg-same.sqlite" --db "$TMP/v1a.sqlite" --db2 "$TMP/v1c.sqlite"
expect_eq "aggregate source_commit when inputs agree" "aaa" "$(q "$TMP/agg-same.sqlite" "SELECT v FROM meta WHERE k='source_commit'")"

# ---------------------------------------------------------------------------
# 6. content_hash: stable for identical content, changes with coverage rows
# ---------------------------------------------------------------------------
build_fresh "$TMP/fresh2.sqlite" abc123
expect_eq "content_hash stable for identical content" \
  "$(q "$TMP/fresh.sqlite" "SELECT v FROM meta WHERE k='content_hash'")" \
  "$(q "$TMP/fresh2.sqlite" "SELECT v FROM meta WHERE k='content_hash'")"

build_fresh "$TMP/fresh3.sqlite" other-commit
expect_eq "content_hash ignores source_commit" \
  "$(q "$TMP/fresh.sqlite" "SELECT v FROM meta WHERE k='content_hash'")" \
  "$(q "$TMP/fresh3.sqlite" "SELECT v FROM meta WHERE k='content_hash'")"

run "$TG" aggregate --out "$TMP/agg-a.sqlite" --db "$TMP/v1a.sqlite"
expect_rc "aggregate of single v1 input" 0 "$RC"
if [ "$(q "$TMP/agg-a.sqlite" "SELECT v FROM meta WHERE k='content_hash'")" \
     != "$(q "$TMP/agg.sqlite" "SELECT v FROM meta WHERE k='content_hash'")" ]; then
  ok "content_hash changes when test rows change"
else
  no "content_hash changes when test rows change"
fi

# Same vocabulary, different per-test line coverage -> different blob -> different hash.
make_index "$TMP/cov1.sqlite" 1 aaa \
  "INSERT INTO cov_test VALUES(0,'org.x.ATest');
   INSERT INTO cov_class VALUES(0,'org.x.C');
   INSERT INTO cov_data VALUES(0, x'$(mkblob 0 1 1)');"
make_index "$TMP/cov2.sqlite" 1 aaa \
  "INSERT INTO cov_test VALUES(0,'org.x.ATest');
   INSERT INTO cov_class VALUES(0,'org.x.C');
   INSERT INTO cov_data VALUES(0, x'$(mkblob 0 1 2)');"
run "$TG" aggregate --out "$TMP/cov-agg1.sqlite" --db "$TMP/cov1.sqlite"
expect_rc "aggregate of v1 input with coverage blob" 0 "$RC"
run "$TG" aggregate --out "$TMP/cov-agg2.sqlite" --db "$TMP/cov2.sqlite"
expect_rc "aggregate of changed coverage blob" 0 "$RC"
if [ "$(q "$TMP/cov-agg1.sqlite" "SELECT v FROM meta WHERE k='content_hash'")" \
     != "$(q "$TMP/cov-agg2.sqlite" "SELECT v FROM meta WHERE k='content_hash'")" ]; then
  ok "content_hash changes when coverage blob changes"
else
  no "content_hash changes when coverage blob changes"
fi

# ---------------------------------------------------------------------------
# 7. affected.sh: exit 3 -> force_full marker, lookup continues
# ---------------------------------------------------------------------------
# Self-contained git fixture: a throwaway repo with one commit pair touching a
# single .java file, plus copies of the tool scripts. No dependency on this
# repo's history, so it works on a shallow CI checkout and after history
# rewrites.
AREPO="$TMP/affected-repo"
mkdir -p "$AREPO/tools/test-graph" "$AREPO/dspace-api/src/main/java/org/dspace"
cp "$AFFECTED" "$AREPO/tools/test-graph/affected.sh"
cp "$TG" "$AREPO/tools/test-graph/run.sh"
cp "$REPO/tools/test-graph/TestGraph.java" "$AREPO/tools/test-graph/TestGraph.java"
printf 'public class Foo {\n    void a() {}\n}\n' >"$AREPO/dspace-api/src/main/java/org/dspace/Foo.java"
gitfixture() { git -C "$AREPO" -c user.email=t@example.invalid -c user.name=t "$@"; }
git -C "$AREPO" init -q
gitfixture add -A
gitfixture commit -qm base
printf 'public class Foo {\n    void a() {}\n    void b() {}\n}\n' >"$AREPO/dspace-api/src/main/java/org/dspace/Foo.java"
gitfixture add -A
gitfixture commit -qm change

run bash "$AREPO/tools/test-graph/affected.sh" --db "$TMP/legacy.sqlite" --base HEAD~1 --head HEAD --out "$TMP/aff"
expect_rc "affected.sh does not abort on exit 3" 0 "$RC"
if [ -f "$TMP/aff/force_full" ]; then
  ok "affected.sh writes force_full on exit 3"
  expect_contains "force_full records the exit-3 reason" "exit 3" "$(cat "$TMP/aff/force_full")"
else
  no "affected.sh writes force_full on exit 3" "marker missing; log: $(tail -c 300 "$TMP/aff/impacted.err" 2>/dev/null)"
fi
# The marker must not blame the reflection model when the real cause is the format.
expect_not_contains "legacy force_full does not blame reflection" \
  "predates reflection_sites" "$(cat "$TMP/aff/force_full" 2>/dev/null)"

# A current-format index without reflection_sites: only the reflection check can
# fail, and the marker must name that cause.
make_index "$TMP/v1-no-reflection.sqlite" 1 aaa
run bash "$AREPO/tools/test-graph/affected.sh" --db "$TMP/v1-no-reflection.sqlite" --base HEAD~1 --head HEAD --out "$TMP/aff-refl"
expect_rc "affected.sh continues when the reflection model is missing" 0 "$RC"
expect_contains "force_full names the reflection cause" "reflection" \
  "$(cat "$TMP/aff-refl/force_full" 2>/dev/null)"

# A symbolic base (HEAD~1) must not trigger the "baseline tip moved" warning:
# the comparison is between the merge-base and the resolved base commit.
run bash "$AREPO/tools/test-graph/affected.sh" --db "$TMP/fresh.sqlite" --base HEAD~1 --head HEAD --out "$TMP/aff-sym"
expect_rc "affected.sh accepts a symbolic base" 0 "$RC"
expect_not_contains "affected.sh does not warn for a symbolic base" "baseline tip moved" "$(ERR)"

run bash "$AREPO/tools/test-graph/affected.sh" --db "$TMP/fresh.sqlite" --base no-such-ref --head HEAD --out "$TMP/aff-badbase"
expect_rc "affected.sh rejects an unresolvable base" 1 "$RC"
expect_contains "affected.sh explains the unresolvable base" "does not resolve" "$(ERR)"

# A lookup that SUCCEEDS but writes to stderr must stay a hard error (pre-existing
# behavior: stderr means the tool is unhappy, so the set may be incomplete). Stub
# run.sh to reproduce it without needing a misbehaving real index.
cat >"$AREPO/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
echo "noisy but successful lookup" >&2
exit 0
STUB
run bash "$AREPO/tools/test-graph/affected.sh" --db "$TMP/legacy.sqlite" --base HEAD~1 --head HEAD --out "$TMP/aff-noisy"
expect_rc "affected.sh keeps stderr of a successful lookup a hard error" 1 "$RC"
if [ -f "$TMP/aff-noisy/force_full" ]; then
  no "noisy success does not force full" "unexpected force_full marker"
else
  ok "noisy success does not force full"
fi
expect_contains "affected.sh reports the noisy lookup" "refusing to emit" "$(ERR)"

# ---------------------------------------------------------------------------
# 7b. affected.sh: FQCN CSVs next to the simple-name CSVs (MF-07)
# ---------------------------------------------------------------------------
# The simple-name CSVs stay the plan key for now, but the per-class report
# assertion downstream must match TEST-<fqcn>.xml exactly: a simple name can be
# satisfied by a same-named class from another module/package. The FQCN files
# keep the full lookup class (only the method is stripped) and the bare FQCN of
# a changed test file.
#
# Assertions use exact comma-separated membership (not substring): a stripped
# bare FQCN sorts last with no trailing comma, so "org.dspace," would never
# catch it.
csv_items() { # csv -> one item per line
  [ -n "$1" ] || return 0
  printf '%s\n' "$1" | tr ',' '\n'
}
csv_has() { # csv needle -> exact membership
  csv_items "$1" | grep -qxF -- "$2"
}
csv_count() { # csv needle -> occurrences (0 when absent)
  csv_items "$1" | grep -cxF -- "$2" || true
}
expect_csv_has() { # name csv needle
  if csv_has "$2" "$3"; then ok "$1"; else no "$1" "missing '$3' in: $2"; fi
}
expect_csv_lacks() { # name csv needle
  if csv_has "$2" "$3"; then no "$1" "unexpected '$3' in: $2"; else ok "$1"; fi
}
expect_csv_count() { # name csv needle want
  local got; got="$(csv_count "$2" "$3")"
  if [ "$got" -eq "$4" ]; then ok "$1"; else no "$1" "want $4 x '$3', got $got in: $2"; fi
}
expect_file_empty() { # name path
  if [ -f "$2" ] && [ ! -s "$2" ]; then
    ok "$1"
  else
    no "$1" "missing or non-empty: $(cat "$2" 2>/dev/null)"
  fi
}

AFQ="$TMP/affected-fqcn"
mkdir -p "$AFQ/tools/test-graph" "$AFQ/dspace-api/src/test/java/org/dspace"
cp "$AFFECTED" "$AFQ/tools/test-graph/affected.sh"
cat >"$AFQ/tools/test-graph/run.sh" <<'STUB'
#!/usr/bin/env bash
# Controlled lookup output: the tokens in $TG_EMIT, one per line.
case "$1" in
  refine) [ -f "${TG_EMIT:-}" ] && cat "$TG_EMIT" ;;
esac
exit 0
STUB
chmod +x "$AFQ/tools/test-graph/run.sh"
printf 'base\n' >"$AFQ/README.md"
git -C "$AFQ" init -q
gitfixtureA() { git -C "$AFQ" -c user.email=t@example.invalid -c user.name=t "$@"; }
gitfixtureA add -A
gitfixtureA commit -qm base
# c1: a UT and an IT changed test file.
printf 'public class NewFeatureTest {}\n' >"$AFQ/dspace-api/src/test/java/org/dspace/NewFeatureTest.java"
printf 'public class OtherITCase {}\n' >"$AFQ/dspace-api/src/test/java/org/dspace/OtherITCase.java"
gitfixtureA add -A
gitfixtureA commit -qm change
# c2: docs only (empty selection).
printf 'docs only\n' >>"$AFQ/README.md"
gitfixtureA add -A
gitfixtureA commit -qm docs
# c3/c4: one-sided selections (IT-only, then UT-only).
printf 'public class OnlyIT {}\n' >"$AFQ/dspace-api/src/test/java/org/dspace/OnlyIT.java"
gitfixtureA add -A
gitfixtureA commit -qm only-it
printf 'public class OnlyTest {}\n' >"$AFQ/dspace-api/src/test/java/org/dspace/OnlyTest.java"
gitfixtureA add -A
gitfixtureA commit -qm only-ut

# Main run: cross-package same simple names (UT and IT), a class returned by
# the lookup AND changed as a test file (cross-source dedup), a bare class
# token from a lookup, and a UT/IT mix.
cat >"$TMP/emit-main.txt" <<'EOF'
org.a.SomeTest.testOne
org.b.SomeTest.testTwo
org.a.SomeTest.testThree
org.x.FooIT.testIt
org.x.BarITCase.testX
org.a.SameIT.testA
org.b.SameIT.testB
org.dspace.NewFeatureTest.testDedup
org.c.BareLookupTest
org.dspace.HarvestRuleTest.DoRule__1
org.dspace.app.rest.HarvestSettingsControllerIT.GetSettings__1
EOF
run env TG_EMIT="$TMP/emit-main.txt" bash "$AFQ/tools/test-graph/affected.sh" \
  --db "$TMP/no-such-fqcn.sqlite" --base HEAD~4 --head HEAD~3 --out "$TMP/aff-fqcn"
expect_rc "affected.sh FQCN probe runs" 0 "$RC"
UT_SIMPLE="$(cat "$TMP/aff-fqcn/ut.csv")"
IT_SIMPLE="$(cat "$TMP/aff-fqcn/it.csv")"
UT_FQ="$(cat "$TMP/aff-fqcn/ut-fqcn.csv")"
IT_FQ="$(cat "$TMP/aff-fqcn/it-fqcn.csv")"
# Backward compatibility: the simple-name CSVs are byte-identical (modulo the
# trailing newline) to the pre-FQCN behavior.
expect_eq "ut.csv keeps simple names" "BareLookupTest,HarvestRuleTest,NewFeatureTest,SomeTest" "$UT_SIMPLE"
expect_eq "it.csv keeps simple names" "BarITCase,FooIT,HarvestSettingsControllerIT,OtherITCase,SameIT" "$IT_SIMPLE"
# Class.method keeps the class FQCN (only the method is stripped), across packages.
# Per-test keys carry __N even when the JUnit method starts uppercase.
expect_eq "ut-fqcn.csv keeps fully-qualified class names" \
  "org.a.SomeTest,org.b.SomeTest,org.c.BareLookupTest,org.dspace.HarvestRuleTest,org.dspace.NewFeatureTest" "$UT_FQ"
expect_eq "it-fqcn.csv splits UT/IT by simple name and keeps the FQCN" \
  "org.a.SameIT,org.b.SameIT,org.dspace.OtherITCase,org.dspace.app.rest.HarvestSettingsControllerIT,org.x.BarITCase,org.x.FooIT" "$IT_FQ"
expect_csv_has "uppercase method with __N keeps its class" "$IT_FQ" \
  "org.dspace.app.rest.HarvestSettingsControllerIT"
expect_csv_lacks "uppercase method with __N is not kept as a class token" "$IT_FQ" \
  "GetSettings__1"
# Cross-source dedup: one class selected by a lookup and as a changed test file.
expect_csv_count "ut-fqcn.csv dedups a lookup hit and a changed test file" \
  "$UT_FQ" "org.dspace.NewFeatureTest" 1
# Same simple IT name from two packages: both FQCNs kept, simple name collapsed.
expect_csv_has "it-fqcn.csv keeps org.a.SameIT" "$IT_FQ" "org.a.SameIT"
expect_csv_has "it-fqcn.csv keeps org.b.SameIT" "$IT_FQ" "org.b.SameIT"
expect_csv_count "it.csv collapses the same simple IT name" "$IT_SIMPLE" "SameIT" 1
# A bare class token from a lookup (no method) is kept whole, not reduced to
# its package: the last segment starts uppercase, so it cannot be a method.
expect_csv_has "a bare lookup class keeps its FQCN" "$UT_FQ" "org.c.BareLookupTest"
expect_csv_lacks "a bare lookup class is not reduced to its package" "$UT_FQ" "org.c"
# A changed test file stays a bare FQCN: never reduced to its package. Exact
# membership catches a stripped FQCN even when it sorts last.
expect_csv_lacks "ut-fqcn.csv does not strip a bare test FQCN to its package" "$UT_FQ" "org.dspace"
expect_csv_lacks "it-fqcn.csv does not strip a bare test FQCN to its package" "$IT_FQ" "org.dspace"

# An empty selection must produce empty files, not missing ones.
run env TG_EMIT="$TMP/emit-main.txt" bash "$AFQ/tools/test-graph/affected.sh" \
  --db "$TMP/no-such-fqcn.sqlite" --base HEAD~3 --head HEAD~2 --out "$TMP/aff-fqcn-empty"
expect_rc "affected.sh empty selection runs" 0 "$RC"
for csv in ut.csv it.csv ut-fqcn.csv it-fqcn.csv; do
  if [ -f "$TMP/aff-fqcn-empty/$csv" ] && [ ! -s "$TMP/aff-fqcn-empty/$csv" ]; then
    ok "empty selection writes an empty $csv"
  else
    no "empty selection writes an empty $csv" "missing or non-empty: $(cat "$TMP/aff-fqcn-empty/$csv" 2>/dev/null)"
  fi
done

# One-sided selections: only IT, then only UT. The other side must be an
# existing EMPTY file, not a missing one and not a stale copy.
printf 'org.x.FooIT.testIt\n' >"$TMP/emit-it.txt"
run env TG_EMIT="$TMP/emit-it.txt" bash "$AFQ/tools/test-graph/affected.sh" \
  --db "$TMP/no-such-fqcn.sqlite" --base HEAD~2 --head HEAD~1 --out "$TMP/aff-fqcn-it"
expect_rc "affected.sh IT-only selection runs" 0 "$RC"
expect_file_empty "IT-only selection leaves ut.csv empty" "$TMP/aff-fqcn-it/ut.csv"
expect_file_empty "IT-only selection leaves ut-fqcn.csv empty" "$TMP/aff-fqcn-it/ut-fqcn.csv"
expect_eq "IT-only selection keeps it.csv" "FooIT,OnlyIT" "$(cat "$TMP/aff-fqcn-it/it.csv")"
expect_eq "IT-only selection keeps it-fqcn.csv" "org.dspace.OnlyIT,org.x.FooIT" "$(cat "$TMP/aff-fqcn-it/it-fqcn.csv")"

printf 'org.a.SomeTest.testOne\n' >"$TMP/emit-ut.txt"
run env TG_EMIT="$TMP/emit-ut.txt" bash "$AFQ/tools/test-graph/affected.sh" \
  --db "$TMP/no-such-fqcn.sqlite" --base HEAD~1 --head HEAD --out "$TMP/aff-fqcn-ut"
expect_rc "affected.sh UT-only selection runs" 0 "$RC"
expect_file_empty "UT-only selection leaves it.csv empty" "$TMP/aff-fqcn-ut/it.csv"
expect_file_empty "UT-only selection leaves it-fqcn.csv empty" "$TMP/aff-fqcn-ut/it-fqcn.csv"
expect_eq "UT-only selection keeps ut.csv" "OnlyTest,SomeTest" "$(cat "$TMP/aff-fqcn-ut/ut.csv")"
expect_eq "UT-only selection keeps ut-fqcn.csv" "org.a.SomeTest,org.dspace.OnlyTest" "$(cat "$TMP/aff-fqcn-ut/ut-fqcn.csv")"

# ---------------------------------------------------------------------------
# 8. aggregate provenance: unknown vs known is a disagreement -> "mixed"
# ---------------------------------------------------------------------------
make_index "$TMP/v1-nocommit.sqlite" 1 "" "INSERT INTO cov_test VALUES(0,'org.x.DTest');"
run "$TG" aggregate --out "$TMP/agg-unknown.sqlite" --db "$TMP/v1a.sqlite" --db2 "$TMP/v1-nocommit.sqlite"
expect_rc "aggregate with one unknown input" 0 "$RC"
expect_eq "aggregate source_commit is mixed when one input lacks provenance" "mixed" \
  "$(q "$TMP/agg-unknown.sqlite" "SELECT v FROM meta WHERE k='source_commit'")"
run "$TG" aggregate --out "$TMP/agg-allunknown.sqlite" --db "$TMP/v1-nocommit.sqlite"
expect_eq "aggregate source_commit unknown when all inputs lack provenance" "unknown" \
  "$(q "$TMP/agg-allunknown.sqlite" "SELECT v FROM meta WHERE k='source_commit'")"

# ---------------------------------------------------------------------------
# 9. a missing index file is an error, not a silent "legacy -> force full"
# ---------------------------------------------------------------------------
MISSING="$TMP/missing-index.sqlite"
run "$TG" impacted --db "$MISSING" --property some.key
expect_rc "impacted rejects a missing index" 1 "$RC"
expect_contains "missing index stderr is clear" "not found" "$(ERR)"
if [ -e "$MISSING" ]; then
  no "missing index file is not created"
else
  ok "missing index file is not created"
fi

# reflection-resolve is a reader too: a missing path must not become an empty DB.
MISSING_REFL="$TMP/missing-reflection.sqlite"
printf 'org.dspace.Foo\n' >"$TMP/changed.txt"
RC=0; "$TG" reflection-resolve --db "$MISSING_REFL" <"$TMP/changed.txt" >"$TMP/out" 2>"$TMP/err" || RC=$?
expect_rc "reflection-resolve rejects a missing index" 1 "$RC"
expect_contains "reflection-resolve missing-index stderr is clear" "not found" "$(cat "$TMP/err")"
if [ -e "$MISSING_REFL" ]; then
  no "reflection-resolve does not create the missing index"
else
  ok "reflection-resolve does not create the missing index"
fi

# refine must validate the DB even when the diff leaves nothing to refine.
: >"$TMP/empty.diff"
MISSING_REFINE="$TMP/missing-refine.sqlite"
run "$TG" refine --csv --db "$MISSING_REFINE" --diff "$TMP/empty.diff"
expect_rc "refine rejects a missing index with an empty diff" 1 "$RC"
expect_contains "refine missing-index stderr is clear" "not found" "$(ERR)"
run "$TG" refine --csv --db "$MISSING_REFINE" --diff "$TMP/foo.diff"
expect_rc "refine rejects a missing index with a Java diff" 1 "$RC"
if [ -e "$MISSING_REFINE" ]; then
  no "refine does not create the missing index"
else
  ok "refine does not create the missing index"
fi

# ---------------------------------------------------------------------------
# 10. reflection-resolve: exit 3 names the real cause (format vs reflection)
# ---------------------------------------------------------------------------
RC=0; "$TG" reflection-resolve --db "$TMP/legacy.sqlite" <"$TMP/changed.txt" >"$TMP/out" 2>"$TMP/err" || RC=$?
expect_rc "reflection-resolve rejects a legacy index" 3 "$RC"
expect_contains "reflection-resolve names the format as the cause" "format_version" "$(cat "$TMP/err")"

RC=0; "$TG" reflection-resolve --db "$TMP/v1-no-reflection.sqlite" <"$TMP/changed.txt" >"$TMP/out" 2>"$TMP/err" || RC=$?
expect_rc "reflection-resolve fails closed without reflection_sites" 3 "$RC"
expect_contains "reflection-resolve names the reflection model" "reflection_sites" "$(cat "$TMP/err")"

# ---------------------------------------------------------------------------
# 11. cross-module impact: a change in module A must select a test in module B
#
# Design (option 1 + a compact variant of option 2):
#   - `static` keeps project reference targets even when they are compiled in
#     another module: the module universe no longer truncates project edges.
#     `aggregate` already unions class_refs, so reverse closure from a changed
#     api class reaches webapp classes and the tests covering them. Project
#     packages are discovered from the sibling modules' sources (org.dspace.
#     is the fallback), so dspace-sword's org.purl.sword counts too.
#   - `build` records a class-level coverage marker (an empty line set) for
#     project classes a test executed but that live outside this module's
#     compiled class dirs. `refine` treats that marker as "lines unknown, keep"
#     instead of dropping the test; without it line-level narrowing discards
#     exactly the cross-module tests the static edges just selected.
#   Both changes are additive: no existing edge or candidate is removed, the
#   graph stays class->class (no per-(class,test) rows), and duplicate FQCNs
#   across modules stay one graph node whose coverage aggregate unions - every
#   matching test is selected, never one picked module.
# ---------------------------------------------------------------------------
M2="${M2:-$HOME/.m2/repository}"
JACOCO_CORE=""
if command -v javac >/dev/null 2>&1; then
  JACOCO_CORE="$(find "$M2/org/jacoco/org.jacoco.core" -name 'org.jacoco.core-*.jar' \
    ! -name '*-sources.jar' 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$JACOCO_CORE" ]; then
  echo "SKIP: cross-module fixture (javac or the jacoco core jar is not available)"
  SKIPPED=1
else
  XMOD="$TMP/cross-module"
  API="$XMOD/api"
  WEB="$XMOD/webapp"
  mkdir -p \
    "$API/src/main/java/org/dspace/api" "$API/src/main/java/org/dspace/shared" \
    "$API/src/main/java/org/purl/sword" \
    "$API/src/test/java/org/dspace/api" "$API/target/classes" "$API/target/test-classes" \
    "$WEB/src/main/java/org/dspace/web" "$WEB/src/main/java/org/dspace/shared" \
    "$WEB/src/test/java/org/dspace/web" "$WEB/target/classes" "$WEB/target/test-classes" \
    "$API/target/per-test" "$WEB/target/per-test" "$XMOD/lib/src/org/example" "$XMOD/lib/classes"
  # The fixture modules look like reactor modules: project-package discovery
  # only considers sibling directories with a pom.xml.
  : >"$API/pom.xml"
  : >"$WEB/pom.xml"

  cat >"$API/src/main/java/org/dspace/api/ApiModel.java" <<'JAVA'
package org.dspace.api;
public class ApiModel {
    public static int value() {
        return 41;
    }
}
JAVA
  cat >"$API/src/main/java/org/dspace/api/ApiService.java" <<'JAVA'
package org.dspace.api;
public class ApiService {
    public static int work() {
        return ApiModel.value() + 1;
    }
}
JAVA
  cat >"$API/src/main/java/org/dspace/shared/Util.java" <<'JAVA'
package org.dspace.shared;
public class Util {
    public static String name() {
        return "api";
    }
}
JAVA
  cat >"$API/src/test/java/org/dspace/api/ApiServiceTest.java" <<'JAVA'
package org.dspace.api;
import org.dspace.shared.Util;
public class ApiServiceTest {
    public static void main(String[] args) {
        ApiService.work();
        Util.name();
    }
}
JAVA
  cat >"$API/src/main/java/org/purl/sword/SwordThing.java" <<'JAVA'
package org.purl.sword;
public class SwordThing {
    public static String name() {
        return "sword";
    }
}
JAVA
  cat >"$XMOD/lib/src/org/example/ThirdParty.java" <<'JAVA'
package org.example;
public class ThirdParty {
    public static String name() {
        return "third";
    }
}
JAVA
  cat >"$WEB/src/main/java/org/dspace/web/WebHelper.java" <<'JAVA'
package org.dspace.web;
import org.dspace.api.ApiModel;
import org.purl.sword.SwordThing;
public class WebHelper {
    public ApiModel model;
    public SwordThing sword;
    public org.example.ThirdParty third;
    public void touch() {
    }
}
JAVA
  cat >"$WEB/src/main/java/org/dspace/web/WebController.java" <<'JAVA'
package org.dspace.web;
import org.dspace.api.ApiService;
public class WebController {
    public int handle() {
        return ApiService.work();
    }
}
JAVA
  cat >"$WEB/src/main/java/org/dspace/shared/Util.java" <<'JAVA'
package org.dspace.shared;
public class Util {
    public static String name() {
        return "web";
    }
}
JAVA
  cat >"$WEB/src/test/java/org/dspace/web/WebControllerIT.java" <<'JAVA'
package org.dspace.web;
import org.dspace.shared.Util;
public class WebControllerIT {
    public static void main(String[] args) {
        new WebController().handle();
        new WebHelper().touch();
        Util.name();
    }
}
JAVA

  # Per-test .exec writer: the real JaCoCo agent needs a separate runtime jar,
  # so write the same exec format with the core API already required by run.sh.
  # Every probe of the listed class is marked hit (the fixture "test" executed
  # it), which the Analyzer turns into full line coverage.
  cat >"$XMOD/ExecWriter.java" <<'JAVA'
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfo;
import org.jacoco.core.internal.data.CRC64;

public class ExecWriter {
    public static void main(String[] args) throws Exception {
        try (FileOutputStream out = new FileOutputStream(args[0])) {
            ExecutionDataWriter w = new ExecutionDataWriter(out);
            w.visitSessionInfo(new SessionInfo("probe", 1L, 2L));
            for (int i = 1; i < args.length; i += 2) {
                byte[] bytes = Files.readAllBytes(Paths.get(args[i + 1]));
                ExecutionData d = new ExecutionData(CRC64.classId(bytes), args[i], 4096);
                Arrays.fill(d.getProbes(), true);
                w.visitClassExecution(d);
            }
        }
    }
}
JAVA

  XMOD_OK=1
  javac -d "$XMOD/lib/classes" "$XMOD/lib/src/org/example/ThirdParty.java" \
    2>"$XMOD/javac-lib.log" || XMOD_OK=0
  javac -d "$API/target/classes" \
    "$API/src/main/java/org/dspace/api/ApiModel.java" \
    "$API/src/main/java/org/dspace/api/ApiService.java" \
    "$API/src/main/java/org/dspace/shared/Util.java" \
    "$API/src/main/java/org/purl/sword/SwordThing.java" 2>"$XMOD/javac-api.log" || XMOD_OK=0
  javac -cp "$API/target/classes:$XMOD/lib/classes" -d "$WEB/target/classes" \
    "$WEB/src/main/java/org/dspace/web/WebHelper.java" \
    "$WEB/src/main/java/org/dspace/web/WebController.java" \
    "$WEB/src/main/java/org/dspace/shared/Util.java" 2>"$XMOD/javac-web.log" || XMOD_OK=0
  javac -cp "$API/target/classes" -d "$API/target/test-classes" \
    "$API/src/test/java/org/dspace/api/ApiServiceTest.java" 2>"$XMOD/javac-api-test.log" || XMOD_OK=0
  javac -cp "$WEB/target/classes:$API/target/classes" -d "$WEB/target/test-classes" \
    "$WEB/src/test/java/org/dspace/web/WebControllerIT.java" 2>"$XMOD/javac-web-test.log" || XMOD_OK=0
  javac -cp "$JACOCO_CORE" -d "$XMOD/writer" "$XMOD/ExecWriter.java" 2>"$XMOD/javac-writer.log" || XMOD_OK=0
  if [ "$XMOD_OK" -eq 1 ]; then
    ok "cross-module fixture compiles"
  else
    no "cross-module fixture compiles" "$(cat "$XMOD"/javac-*.log | head -3)"
  fi

  java -cp "$XMOD/writer:$JACOCO_CORE" ExecWriter \
    "$API/target/per-test/org.dspace.api.ApiServiceTest.testWork__1.exec" \
    org.dspace.api.ApiServiceTest "$API/target/test-classes/org/dspace/api/ApiServiceTest.class" \
    org.dspace.api.ApiService "$API/target/classes/org/dspace/api/ApiService.class" \
    org.dspace.api.ApiModel "$API/target/classes/org/dspace/api/ApiModel.class" \
    org.dspace.shared.Util "$API/target/classes/org/dspace/shared/Util.class"
  # Deliberately NO ApiService row for the webapp IT: the only way it can be
  # selected for an ApiService change is the static edge
  # WebController -> ApiService, so deleting class_refs must lose it.
  # ApiModel IS executed (it pins the class-level coverage marker).
  java -cp "$XMOD/writer:$JACOCO_CORE" ExecWriter \
    "$WEB/target/per-test/org.dspace.web.WebControllerIT.testIt__1.exec" \
    org.dspace.web.WebControllerIT "$WEB/target/test-classes/org/dspace/web/WebControllerIT.class" \
    org.dspace.web.WebController "$WEB/target/classes/org/dspace/web/WebController.class" \
    org.dspace.web.WebHelper "$WEB/target/classes/org/dspace/web/WebHelper.class" \
    org.dspace.shared.Util "$WEB/target/classes/org/dspace/shared/Util.class" \
    org.dspace.api.ApiModel "$API/target/classes/org/dspace/api/ApiModel.class"

  run "$TG" static --module "$API"
  expect_rc "cross-module api static pass" 0 "$RC"
  run "$TG" static --module "$WEB"
  expect_rc "cross-module webapp static pass" 0 "$RC"

  # Option 1 pinned directly: a webapp class that only names an api type in a
  # field descriptor (the api class is never executed) must still be an edge.
  EDGES_WEB="$WEB/target/test-graph/edges.tsv"
  if grep -qF $'org.dspace.web.WebHelper\torg.dspace.api.ApiModel' "$EDGES_WEB"; then
    ok "static keeps a descriptor-only cross-module edge"
  else
    no "static keeps a descriptor-only cross-module edge" "edge WebHelper -> ApiModel missing"
  fi
  if grep -qF $'org.dspace.web.WebController\torg.dspace.api.ApiService' "$EDGES_WEB"; then
    ok "static keeps a call cross-module edge"
  else
    no "static keeps a call cross-module edge" "edge WebController -> ApiService missing"
  fi
  # The project namespace is not just org.dspace.: dspace-sword owns
  # org.purl.sword. The source-derived prefix set must keep that edge...
  if grep -qF $'org.dspace.web.WebHelper\torg.purl.sword.SwordThing' "$EDGES_WEB"; then
    ok "static keeps a non-org.dspace project edge"
  else
    no "static keeps a non-org.dspace project edge" "edge WebHelper -> SwordThing missing"
  fi
  # ...while a real third-party class must stay out of the graph, so a mutant
  # that simply keeps every target fails here.
  if grep -qF $'org.dspace.web.WebHelper\torg.example.ThirdParty' "$EDGES_WEB"; then
    no "static filters third-party targets" "unexpected edge WebHelper -> ThirdParty"
  else
    ok "static filters third-party targets"
  fi

  run "$TG" build --module "$API" --per-test "$API/target/per-test" \
    --classes "$API/target/classes:$API/target/test-classes" \
    --db "$API/target/test-graph/impact-index.sqlite"
  expect_rc "cross-module api partial builds" 0 "$RC"
  run "$TG" build --module "$WEB" --per-test "$WEB/target/per-test" \
    --classes "$WEB/target/classes:$WEB/target/test-classes" \
    --db "$WEB/target/test-graph/impact-index.sqlite"
  expect_rc "cross-module webapp partial builds" 0 "$RC"

  # Option 2 (compact variant) pinned: the webapp partial cannot analyze api
  # classes, but it must record that the webapp IT executed ApiModel.
  expect_eq "webapp partial records class-level api coverage" "1" \
    "$(q "$WEB/target/test-graph/impact-index.sqlite" \
       "SELECT count(*) FROM cov_class WHERE name='org.dspace.api.ApiModel'")"

  run "$TG" aggregate --out "$XMOD/root.sqlite" \
    --db "$API/target/test-graph/impact-index.sqlite" \
    --db2 "$WEB/target/test-graph/impact-index.sqlite"
  expect_rc "cross-module aggregate accepts both partials" 0 "$RC"

  run "$TG" impacted --csv --db "$XMOD/root.sqlite" \
    --file "$API/src/main/java/org/dspace/api/ApiModel.java"
  expect_rc "cross-module impacted (api model) succeeds" 0 "$RC"
  AM_OUT="$(OUT)"
  expect_contains "api model change selects the webapp IT" \
    "org.dspace.web.WebControllerIT.testIt__1" "$AM_OUT"
  expect_contains "api model change still selects the api test" \
    "org.dspace.api.ApiServiceTest.testWork__1" "$AM_OUT"

  run "$TG" impacted --csv --db "$XMOD/root.sqlite" \
    --file "$API/src/main/java/org/dspace/api/ApiService.java"
  expect_contains "api service change selects the webapp IT" \
    "org.dspace.web.WebControllerIT.testIt__1" "$(OUT)"
  # Pin that selection to class_refs: the webapp IT never covered ApiService,
  # so with the static edges deleted it must disappear (while the api test,
  # which covered it directly, stays). Without this mutant the assertion above
  # would also pass if the webapp exec had recorded ApiService.
  cp "$XMOD/root.sqlite" "$XMOD/root-no-refs.sqlite"
  sqlite3 "$XMOD/root-no-refs.sqlite" "DELETE FROM class_refs"
  run "$TG" impacted --csv --db "$XMOD/root-no-refs.sqlite" \
    --file "$API/src/main/java/org/dspace/api/ApiService.java"
  expect_not_contains "api service IT comes only from class_refs" \
    "org.dspace.web.WebControllerIT.testIt__1" "$(OUT)"
  expect_contains "api service test survives without class_refs" \
    "org.dspace.api.ApiServiceTest.testWork__1" "$(OUT)"

  run "$TG" impacted --csv --db "$XMOD/root.sqlite" \
    --file "$WEB/src/main/java/org/dspace/web/WebController.java"
  expect_contains "webapp change still selects its own IT (no narrowing)" \
    "org.dspace.web.WebControllerIT.testIt__1" "$(OUT)"

  # Same FQCN compiled in two modules: every matching test, never one module.
  run "$TG" impacted --csv --db "$XMOD/root.sqlite" \
    --file "$API/src/main/java/org/dspace/shared/Util.java"
  expect_contains "duplicate FQCN expands to the api test" \
    "org.dspace.api.ApiServiceTest.testWork__1" "$(OUT)"
  expect_contains "duplicate FQCN expands to the webapp test" \
    "org.dspace.web.WebControllerIT.testIt__1" "$(OUT)"

  # affected.sh uses refine, not impacted --file: line narrowing must keep a
  # cross-module candidate whose lines were never analyzable in its module.
  cat >"$XMOD/api-model.diff" <<'DIFF'
diff --git a/api/src/main/java/org/dspace/api/ApiModel.java b/api/src/main/java/org/dspace/api/ApiModel.java
--- a/api/src/main/java/org/dspace/api/ApiModel.java
+++ b/api/src/main/java/org/dspace/api/ApiModel.java
@@ -1,3 +1,4 @@
 package org.dspace.api;
 public class ApiModel {
     public static int value() {
+        return 41;
DIFF
  run "$TG" refine --csv --db "$XMOD/root.sqlite" --diff "$XMOD/api-model.diff"
  expect_rc "cross-module refine succeeds" 0 "$RC"
  expect_contains "refine keeps the api test that covers the changed line" \
    "org.dspace.api.ApiServiceTest.testWork__1" "$(OUT)"
  expect_contains "refine keeps the webapp IT via class-level coverage" \
    "org.dspace.web.WebControllerIT.testIt__1" "$(OUT)"
fi

# ---------------------------------------------------------------------------
# 12. aggregate coverage merge: union, never last-wins
#
# The same (class, test) pair can arrive from two inputs: a duplicate FQCN
# compiled in two modules, or a baseline plus a merge-patch delta. Replacing
# on decode keeps only the last input's lines and can drop lines a test really
# covered (under-selection); union only ever over-selects, and G6/delta
# pruning works on test KEYS, not lines, so it is not weakened. Each case
# feeds T->{1}, T2->{1} then T->{2}; a diff touching line 1 must still select T.
# ---------------------------------------------------------------------------
cat >"$TMP/merge-line1.diff" <<'DIFF'
diff --git a/m/src/main/java/org/x/C.java b/m/src/main/java/org/x/C.java
--- a/m/src/main/java/org/x/C.java
+++ b/m/src/main/java/org/x/C.java
@@ -0,0 +1,1 @@
+class C {}
DIFF
merge_case() { # <label> <first db> <second db>
  # Both argument orders: the merge must not depend on which input was
  # decoded last (replace would keep only one side and fail one order).
  local label="$1" db1="$2" db2="$3" order dbs
  for order in ab ba; do
    if [ "$order" = ab ]; then
      dbs=(--db "$db1" --db2 "$db2")
    else
      dbs=(--db2 "$db1" --db "$db2")
    fi
    run "$TG" aggregate --out "$TMP/merge-$label-$order.sqlite" "${dbs[@]}"
    expect_rc "aggregate merge ($label $order) succeeds" 0 "$RC"
    run "$TG" refine --csv --db "$TMP/merge-$label-$order.sqlite" --diff "$TMP/merge-line1.diff"
    expect_rc "refine merge ($label $order) succeeds" 0 "$RC"
    expect_contains "merge ($label $order) unions duplicate (class,test) lines" "org.x.Alpha" "$(OUT)"
    expect_contains "merge ($label $order) keeps the other test" "org.x.Beta" "$(OUT)"
  done
}
merge_make() { # <file> <commit> <t lines...>
  local f="$1" commit="$2" tlines="$3"
  # T covers <tlines>, T2 always covers line 1, so line-1 narrowing selects T
  # only when the two inputs' T line sets were unioned.
  make_index "$f" 1 "$commit" \
    "INSERT INTO cov_test VALUES(0,'org.x.Alpha');
     INSERT INTO cov_test VALUES(1,'org.x.Beta');
     INSERT INTO cov_class VALUES(0,'org.x.C');
     INSERT INTO cov_data VALUES(0, x'$(mkblob 0 1 "$tlines" 1 1 1)');"
}

# Cross-module duplicate: two modules compiled the same FQCN, each partial has
# the same test name with different lines. Both line sets are real.
merge_make "$TMP/merge-xmod-a.sqlite" aaa 1
merge_make "$TMP/merge-xmod-b.sqlite" aaa 2
merge_case cross-module "$TMP/merge-xmod-a.sqlite" "$TMP/merge-xmod-b.sqlite"

# Baseline + delta: the delta is fresher but cannot prove the old lines wrong
# (a class/test row missing from the delta means "not observed", not "gone").
merge_make "$TMP/merge-base.sqlite" aaa 1
merge_make "$TMP/merge-delta.sqlite" bbb 2
merge_case baseline-delta "$TMP/merge-base.sqlite" "$TMP/merge-delta.sqlite"

# ---------------------------------------------------------------------------
# 12b. aggregate recomputes property_impact instead of carrying input rows
#
# property_impact is derived state: aggregate rebuilds it from property_refs +
# class_refs + merged coverage. A stale/bogus row in an input (e.g. a key that no
# class reads any more) must not survive, while a real key must be recomputed.
# ---------------------------------------------------------------------------
make_index "$TMP/pi-input.sqlite" 1 aaa \
  "INSERT INTO cov_test VALUES(0,'org.x.PropTest');
   INSERT INTO cov_class VALUES(0,'org.x.Owner');
   INSERT INTO cov_data VALUES(0, x'$(mkblob 0 1 1)');
   INSERT INTO property_refs VALUES('org.x.Owner','real.key','cfg-read');
   INSERT INTO property_impact VALUES('stale.key','org.x.PropTest');"
run "$TG" aggregate --out "$TMP/pi-agg.sqlite" --db "$TMP/pi-input.sqlite"
expect_rc "aggregate with property rows succeeds" 0 "$RC"
expect_eq "aggregate drops a bogus property_impact row" "0" \
  "$(q "$TMP/pi-agg.sqlite" "SELECT count(*) FROM property_impact WHERE key='stale.key'")"
expect_eq "aggregate recomputes property_impact from property_refs" "1" \
  "$(q "$TMP/pi-agg.sqlite" "SELECT count(*) FROM property_impact WHERE key='real.key' AND test='org.x.PropTest'")"

# ---------------------------------------------------------------------------
# 13. Spring annotation attributes (MF-01)
#
# A compiled fixture with local stubs of the Spring test annotations: ASM must
# visit annotation attributes, not just the annotation type, or @Import(Foo),
# @ContextConfiguration(classes/locations), @SpringBootTest(classes),
# @ActiveProfiles, @TestPropertySource and @DynamicPropertySource are invisible.
# Every probe below fails on the pre-MF-01 tool:
#   - no class_refs edge of kind "annotation" (attributes were never visited);
#   - no property_refs/config_consumers rows from annotations;
#   - impacted --property/--configfile does not see the "*" dynamic fallback.
#
# Blast radius of the "*" wildcard: it is deliberately global. Once a class has
# a @DynamicPropertySource method, EVERY --property and --configfile lookup
# selects the tests covering that class, whatever key or file changed: the
# registry can register any key at runtime, so under-selecting is the only
# failure mode this fallback refuses to accept. Over-selection is bounded by the
# reverse closure of that class, not by the module.
# ---------------------------------------------------------------------------
if [ -n "$JACOCO_CORE" ] && command -v javac >/dev/null 2>&1; then
  ANN="$TMP/spring-annotations"
  AMOD="$ANN/mod"
  mkdir -p \
    "$AMOD/src/main/java/org/springframework/context/annotation" \
    "$AMOD/src/main/java/org/springframework/test/context" \
    "$AMOD/src/main/java/org/springframework/boot/test/context" \
    "$AMOD/src/main/java/org/example/config" \
    "$AMOD/src/main/java/org/example/meta" \
    "$AMOD/src/test/java/org/example/test" \
    "$AMOD/src/test/resources" \
    "$AMOD/target/classes" "$AMOD/target/test-classes" "$AMOD/target/per-test" \
    "$ANN/writer"
  # A real resource so config_keys indexes its keys: impacted --configfile then
  # has an exact-key path in addition to the "*" dynamic fallback.
  printf 'annotation.only=1\n' >"$AMOD/src/test/resources/annotation-test.properties"
  # A reactor module so project-package discovery treats the fixture sources as
  # this project's namespace.
  : >"$AMOD/pom.xml"

  cat >"$AMOD/src/main/java/org/springframework/context/annotation/Import.java" <<'JAVA'
package org.springframework.context.annotation;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Import {
    Class<?>[] value() default {};
}
JAVA
  cat >"$AMOD/src/main/java/org/springframework/test/context/ContextConfiguration.java" <<'JAVA'
package org.springframework.test.context;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ContextConfiguration {
    String[] value() default {};
    String[] locations() default {};
    Class<?>[] classes() default {};
    Class<?>[] initializers() default {};
    boolean inheritLocations() default true;
}
JAVA
  cat >"$AMOD/src/main/java/org/springframework/test/context/ActiveProfiles.java" <<'JAVA'
package org.springframework.test.context;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ActiveProfiles {
    String[] value() default {};
    String[] profiles() default {};
    Class<?> resolver() default Object.class;
}
JAVA
  cat >"$AMOD/src/main/java/org/springframework/test/context/TestPropertySource.java" <<'JAVA'
package org.springframework.test.context;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface TestPropertySource {
    String[] value() default {};
    String[] locations() default {};
    String[] properties() default {};
    boolean inheritLocations() default true;
    boolean inheritProperties() default true;
}
JAVA
  cat >"$AMOD/src/main/java/org/springframework/test/context/DynamicPropertySource.java" <<'JAVA'
package org.springframework.test.context;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface DynamicPropertySource {}
JAVA
  cat >"$AMOD/src/main/java/org/springframework/boot/test/context/SpringBootTest.java" <<'JAVA'
package org.springframework.boot.test.context;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface SpringBootTest {
    Class<?>[] classes() default {};
    String[] properties() default {};
    WebEnvironment webEnvironment() default WebEnvironment.MOCK;
    enum WebEnvironment { MOCK, RANDOM_PORT }
}
JAVA

  for c in ImportedConfig MetaConfig BootConfig LocationConfig InitConfig; do
    printf 'package org.example.config;\npublic class %s {}\n' "$c" \
      >"$AMOD/src/main/java/org/example/config/$c.java"
  done
  cat >"$AMOD/src/main/java/org/example/meta/MetaSpringTest.java" <<'JAVA'
package org.example.meta;
import java.lang.annotation.*;
import org.example.config.MetaConfig;
import org.springframework.context.annotation.Import;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@Import(MetaConfig.class)
public @interface MetaSpringTest {}
JAVA
  cat >"$AMOD/src/main/java/org/example/meta/NestedAnn.java" <<'JAVA'
package org.example.meta;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface NestedAnn {
    Inner value() default @Inner;
    @Retention(RetentionPolicy.RUNTIME)
    @Target({})
    @interface Inner {
        Class<?>[] types() default {};
        String label() default "";
    }
}
JAVA
  cat >"$AMOD/src/main/java/org/example/meta/Secret.java" <<'JAVA'
package org.example.meta;
import java.lang.annotation.*;
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Secret {
    Class<?>[] value() default {};
}
JAVA

  cat >"$AMOD/src/test/java/org/example/test/AnnotationTest.java" <<'JAVA'
package org.example.test;
import org.example.config.BootConfig;
import org.example.config.ImportedConfig;
import org.example.config.InitConfig;
import org.example.config.LocationConfig;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
@Import(ImportedConfig.class)
@ContextConfiguration(classes = LocationConfig.class, initializers = InitConfig.class,
        locations = "classpath:context-test.xml")
@SpringBootTest(classes = BootConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"a", "b"})
@TestPropertySource(properties = {"foo.bar=baz", "foo.qux=quux", "annotation.only=x", "flag"},
        locations = "classpath:annotation-test.properties")
public class AnnotationTest {
}
JAVA
  cat >"$AMOD/src/test/java/org/example/test/DynamicTest.java" <<'JAVA'
package org.example.test;
import org.springframework.test.context.DynamicPropertySource;
public class DynamicTest {
    @DynamicPropertySource
    static void dynamicProperties(Object registry) {
    }
}
JAVA
  cat >"$AMOD/src/test/java/org/example/test/MetaAnnotatedTest.java" <<'JAVA'
package org.example.test;
import org.example.meta.MetaSpringTest;
@MetaSpringTest
public class MetaAnnotatedTest {}
JAVA
  cat >"$AMOD/src/test/java/org/example/test/InvisibleAnnotatedTest.java" <<'JAVA'
package org.example.test;
import org.example.config.ImportedConfig;
import org.example.meta.Secret;
@Secret(ImportedConfig.class)
public class InvisibleAnnotatedTest {}
JAVA
  cat >"$AMOD/src/test/java/org/example/test/NestedTest.java" <<'JAVA'
package org.example.test;
import org.example.config.ImportedConfig;
import org.example.meta.NestedAnn;
@NestedAnn(@NestedAnn.Inner(types = ImportedConfig.class, label = "nested"))
public class NestedTest {}
JAVA

  cat >"$ANN/writer/ExecWriter.java" <<'JAVA'
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfo;
import org.jacoco.core.internal.data.CRC64;

public class ExecWriter {
    public static void main(String[] args) throws Exception {
        try (FileOutputStream out = new FileOutputStream(args[0])) {
            ExecutionDataWriter w = new ExecutionDataWriter(out);
            w.visitSessionInfo(new SessionInfo("probe", 1L, 2L));
            for (int i = 1; i < args.length; i += 2) {
                byte[] bytes = Files.readAllBytes(Paths.get(args[i + 1]));
                ExecutionData d = new ExecutionData(CRC64.classId(bytes), args[i], 4096);
                Arrays.fill(d.getProbes(), true);
                w.visitClassExecution(d);
            }
        }
    }
}
JAVA

  ANN_OK=1
  javac -d "$AMOD/target/classes" $(find "$AMOD/src/main/java" -name '*.java') \
    2>"$ANN/javac-main.log" || ANN_OK=0
  javac -cp "$AMOD/target/classes" -d "$AMOD/target/test-classes" \
    $(find "$AMOD/src/test/java" -name '*.java') 2>"$ANN/javac-test.log" || ANN_OK=0
  javac -cp "$JACOCO_CORE" -d "$ANN/writer" "$ANN/writer/ExecWriter.java" \
    2>"$ANN/javac-writer.log" || ANN_OK=0
  if [ "$ANN_OK" -eq 1 ]; then
    ok "spring annotation fixture compiles"
  else
    no "spring annotation fixture compiles" "$(cat "$ANN"/javac-*.log | head -3)"
  fi

  java -cp "$ANN/writer:$JACOCO_CORE" ExecWriter \
    "$AMOD/target/per-test/org.example.test.AnnotationTest.testAnnotation__1.exec" \
    org.example.test.AnnotationTest "$AMOD/target/test-classes/org/example/test/AnnotationTest.class"
  java -cp "$ANN/writer:$JACOCO_CORE" ExecWriter \
    "$AMOD/target/per-test/org.example.test.DynamicTest.testDynamic__1.exec" \
    org.example.test.DynamicTest "$AMOD/target/test-classes/org/example/test/DynamicTest.class"
  java -cp "$ANN/writer:$JACOCO_CORE" ExecWriter \
    "$AMOD/target/per-test/org.example.test.MetaAnnotatedTest.testMeta__1.exec" \
    org.example.test.MetaAnnotatedTest "$AMOD/target/test-classes/org/example/test/MetaAnnotatedTest.class"

  run "$TG" static --module "$AMOD"
  expect_rc "spring annotation static pass" 0 "$RC"
  run "$TG" config --module "$AMOD"
  expect_rc "spring annotation config pass" 0 "$RC"
  ANN_DB="$AMOD/target/test-graph/impact-index.sqlite"
  run "$TG" build --module "$AMOD" --per-test "$AMOD/target/per-test" \
    --classes "$AMOD/target/classes:$AMOD/target/test-classes" --db "$ANN_DB"
  expect_rc "spring annotation index builds" 0 "$RC"

  # 1) class literals inside annotation attributes become "annotation" edges.
  expect_eq "annotation @Import value is a class_refs edge" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM class_refs WHERE from_c='org.example.test.AnnotationTest' AND to_c='org.example.config.ImportedConfig' AND kind='annotation'")"
  expect_eq "annotation @ContextConfiguration classes is a class_refs edge" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM class_refs WHERE from_c='org.example.test.AnnotationTest' AND to_c='org.example.config.LocationConfig' AND kind='annotation'")"
  expect_eq "annotation @SpringBootTest classes is a class_refs edge" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM class_refs WHERE from_c='org.example.test.AnnotationTest' AND to_c='org.example.config.BootConfig' AND kind='annotation'")"
  expect_eq "meta-annotation @Import is a class_refs edge from the meta-annotation" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM class_refs WHERE from_c='org.example.meta.MetaSpringTest' AND to_c='org.example.config.MetaConfig' AND kind='annotation'")"
  expect_eq "nested annotation class literal is visited" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM class_refs WHERE from_c='org.example.test.NestedTest' AND to_c='org.example.config.ImportedConfig' AND kind='annotation'")"
  expect_eq "annotation @ContextConfiguration initializers is a class_refs edge" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM class_refs WHERE from_c='org.example.test.AnnotationTest' AND to_c='org.example.config.InitConfig' AND kind='annotation'")"
  expect_eq "invisible (CLASS-retained) annotation attributes are scanned" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM class_refs WHERE from_c='org.example.test.InvisibleAnnotatedTest' AND to_c='org.example.config.ImportedConfig' AND kind='annotation'")"
  # Prove the probe above exercises a genuinely invisible annotation: the value
  # must live in RuntimeInvisibleAnnotations, not in a visible meta-annotation.
  if javap -v -p -classpath "$AMOD/target/test-classes" org.example.test.InvisibleAnnotatedTest \
      2>/dev/null | grep -q 'RuntimeInvisibleAnnotations'; then
    ok "invisible annotation is really CLASS-retained in the fixture"
  else
    no "invisible annotation is really CLASS-retained in the fixture" \
      "RuntimeInvisibleAnnotations missing from the class file"
  fi

  run "$TG" impacted --csv --db "$ANN_DB" \
    --file "$AMOD/src/main/java/org/example/config/ImportedConfig.java"
  expect_contains "@Import target change selects the annotated test" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"
  run "$TG" impacted --csv --db "$ANN_DB" \
    --file "$AMOD/src/main/java/org/example/config/MetaConfig.java"
  expect_contains "meta-annotation target change selects the meta-annotated test" \
    "org.example.test.MetaAnnotatedTest.testMeta__1" "$(OUT)"

  # 2) @ActiveProfiles -> spring.profiles.active, 3) @TestPropertySource properties -> keys.
  expect_eq "@ActiveProfiles maps to spring.profiles.active" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM property_refs WHERE from_c='org.example.test.AnnotationTest' AND key='spring.profiles.active' AND kind='annotation'")"
  expect_eq "@TestPropertySource properties map to keys" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM property_refs WHERE from_c='org.example.test.AnnotationTest' AND key='foo.bar' AND kind='annotation'")"
  expect_eq "@TestPropertySource array keeps every property key" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM property_refs WHERE from_c='org.example.test.AnnotationTest' AND key='foo.qux' AND kind='annotation'")"
  # Spring parses a bare "flag" as key flag with an empty value.
  expect_eq "@TestPropertySource keeps a key without '='" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM property_refs WHERE from_c='org.example.test.AnnotationTest' AND key='flag' AND kind='annotation'")"
  run "$TG" impacted --csv --db "$ANN_DB" --property flag
  expect_contains "key without '=' selects the annotated test" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"
  run "$TG" impacted --csv --db "$ANN_DB" --property spring.profiles.active
  expect_contains "@ActiveProfiles change selects the annotated test" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"
  run "$TG" impacted --csv --db "$ANN_DB" --property foo.bar
  expect_contains "@TestPropertySource key change selects the annotated test" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"

  # 4) @TestPropertySource/@ContextConfiguration locations -> config_consumers.
  expect_eq "@TestPropertySource location becomes a config consumer" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM config_consumers WHERE class='org.example.test.AnnotationTest' AND file LIKE '%annotation-test.properties'")"
  expect_eq "@ContextConfiguration location becomes a config consumer" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM config_consumers WHERE class='org.example.test.AnnotationTest' AND file LIKE '%context-test.xml'")"
  run "$TG" impacted --csv --db "$ANN_DB" \
    --configfile "$AMOD/src/test/resources/annotation-test.properties"
  expect_contains "changed @TestPropertySource file selects the annotated test" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"
  run "$TG" impacted --csv --db "$ANN_DB" \
    --configfile "$AMOD/src/test/resources/context-test.xml"
  expect_contains "changed @ContextConfiguration file selects the annotated test" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"

  # 5) @DynamicPropertySource -> property_refs "*" kind dynamic and the
  #    conservative fallback for any property/config change. DynamicTest owns
  #    the annotation so the exact-key probes above cannot pass via "*".
  expect_eq "@DynamicPropertySource maps to the wildcard key" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM property_refs WHERE from_c='org.example.test.DynamicTest' AND key='*' AND kind='dynamic'")"
  expect_eq "@DynamicPropertySource wildcard has property impact" "1" \
    "$(q "$ANN_DB" "SELECT count(*) FROM property_impact WHERE key='*' AND test='org.example.test.DynamicTest.testDynamic__1'")"
  run "$TG" impacted --csv --db "$ANN_DB" --property some.unrelated.key
  expect_contains "unknown property change selects a dynamic-property test" \
    "org.example.test.DynamicTest.testDynamic__1" "$(OUT)"
  expect_not_contains "unknown property change does not select the static-only test" \
    "org.example.test.AnnotationTest" "$(OUT)"
  run "$TG" impacted --csv --db "$ANN_DB" \
    --configfile "$AMOD/src/test/resources/unknown.properties"
  expect_contains "unknown config file change selects a dynamic-property test" \
    "org.example.test.DynamicTest.testDynamic__1" "$(OUT)"
  expect_not_contains "unknown config file change does not select the static-only test" \
    "org.example.test.AnnotationTest" "$(OUT)"

  # The same facts must survive aggregation: a partial index is merged into the
  # repo-wide one before selection, so the annotation kind and the "*" fallback
  # cannot be build-only.
  run "$TG" aggregate --out "$ANN/root.sqlite" --db "$ANN_DB"
  expect_rc "spring annotation aggregate accepts the partial" 0 "$RC"
  expect_eq "aggregate keeps the annotation edge kind" "1" \
    "$(q "$ANN/root.sqlite" "SELECT count(*) FROM class_refs WHERE from_c='org.example.test.AnnotationTest' AND to_c='org.example.config.ImportedConfig' AND kind='annotation'")"
  run "$TG" impacted --csv --db "$ANN/root.sqlite" \
    --file "$AMOD/src/main/java/org/example/config/ImportedConfig.java"
  expect_contains "aggregated index selects the annotated test" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"
  run "$TG" impacted --csv --db "$ANN/root.sqlite" \
    --configfile "$AMOD/src/test/resources/annotation-test.properties"
  expect_contains "aggregated index keeps annotation config consumers" \
    "org.example.test.AnnotationTest.testAnnotation__1" "$(OUT)"
  run "$TG" impacted --csv --db "$ANN/root.sqlite" --property some.unrelated.key
  expect_contains "aggregated index keeps the dynamic-property fallback" \
    "org.example.test.DynamicTest.testDynamic__1" "$(OUT)"
else
  echo "SKIP: spring annotation fixture (javac or the jacoco core jar is not available)"
  SKIPPED=1
fi

# ---------------------------------------------------------------------------
printf '\n%d passed, %d failed\n' "$PASS" "$FAILN"
if [ "$FAILN" -ne 0 ]; then
  exit 1
fi
# 77 = skipped, distinct from 0 = passed, so a caller can never report a
# skipped suite as green (CI treats 77 as a non-failing skip).
if [ "$SKIPPED" -ne 0 ]; then
  exit 77
fi
