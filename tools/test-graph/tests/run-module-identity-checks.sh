#!/usr/bin/env bash
# Module identity checks (SPEC 4.2-TM / PLAN M1 L105): TestGraph must carry
# (module, FQCN) so PlanCommand never needs the ut-fqcn/it-fqcn sidecars plus a
# workflow `find` to attribute a test to its module.
#
# Covers:
#   - `build` records test class -> module in test_modules and `aggregate`
#     carries it through; the format stays version 1 (an optional additive
#     table, like reflection_sites), so old indexes keep working;
#   - `impacted`/`refine --with-module` tag every selected test with its module,
#     for UT and IT FQCNs, including a test selected across modules;
#   - an index without test_modules is accepted (never exit 3) and emits no
#     module, so PlanCommand falls back to the sidecars;
#   - the new path (`PlanCommand --selection-graph`) needs neither the sidecars
#     nor the workflow's `find` grouping.
#
# Exit codes: 0 all checks ran and passed, 1 failures, 77 no failures but a
# suite was skipped (missing sqlite3/javac/jacoco/jackson or a compiled module)
# so a caller cannot mistake a skip for a pass.
#
# Usage: bash tools/test-graph/tests/run-module-identity-checks.sh
set -uo pipefail

REPO="$(cd "$(dirname "$0")/../../.." && pwd)"
TG="$REPO/tools/test-graph/run.sh"
M2="${M2:-$HOME/.m2/repository}"

if ! command -v sqlite3 >/dev/null 2>&1; then
  echo "SKIP: sqlite3 CLI not available"
  exit 77
fi

TMP="$(mktemp -d "${TMPDIR:-/tmp}/tg-module-identity.XXXXXX")"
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
skip() { SKIPPED=1; printf 'SKIP %s\n' "$1"; }
expect_rc() { # name want got
  if [ "$3" -eq "$2" ]; then ok "$1 (rc=$3)"; else no "$1" "want rc=$2, got rc=$3"; fi
}
expect_eq() { # name want got
  if [ "$2" = "$3" ]; then ok "$1"; else no "$1" "want '$2', got '$3'"; fi
}
expect_line() { # name needle text (exact line membership)
  if printf '%s\n' "$3" | grep -qxF -- "$2"; then
    ok "$1"
  else
    no "$1" "missing line '$2' in: $(printf '%s' "$3" | head -c 300)"
  fi
}
expect_contains() { # name needle haystack
  case "$3" in
    *"$2"*) ok "$1" ;;
    *) no "$1" "missing '$2' in: $(printf '%s' "$3" | head -c 300)" ;;
  esac
}
expect_file_empty() { # name path
  if [ -f "$2" ] && [ ! -s "$2" ]; then ok "$1"; else no "$1" "missing or non-empty: $(cat "$2" 2>/dev/null)"; fi
}

RC=0
run() { # cmd...
  RC=0
  "$@" >"$TMP/out" 2>"$TMP/err" || RC=$?
}
OUT() { cat "$TMP/out"; }
ERR() { cat "$TMP/err"; }
q() { sqlite3 "$1" "$2"; }

# mkblob <varint...>: hex of a deflated cov_data payload, same varint + zlib
# encoding as TestGraph.encodeCoverage. Only the JDK is needed.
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

# make_index <file> <module|-> [extra_sql]
# A complete v1 index. `-` omits test_modules, exactly like an index built
# before module identity existed.
make_index() {
  local f="$1" module="$2" extra="${3:-}"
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
CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
INSERT INTO meta VALUES('format_version','1');
INSERT INTO meta VALUES('source_commit','fixture');
PRAGMA user_version=1;
SQL
  if [ "$module" != "-" ]; then
    sqlite3 "$f" "CREATE TABLE test_modules(test TEXT,module TEXT);"
  fi
}
add_module() { # db test module
  sqlite3 "$1" "INSERT INTO test_modules VALUES('$2','$3');"
}

UTIL_REL="dspace-api/src/main/java/org/dspace/shared/Util.java"
UTIL_FQCN="org.dspace.shared.Util"

# ---------------------------------------------------------------------------
# 1. old index (no test_modules): accepted, no module, output unchanged
# ---------------------------------------------------------------------------
make_index "$TMP/old.sqlite" - \
  "INSERT INTO cov_test VALUES(0,'org.dspace.core.ContextTest.testOne');
   INSERT INTO cov_class VALUES(0,'org.dspace.shared.Util');
   INSERT INTO cov_data VALUES(0, x'$(mkblob 0 1 1)');"

run "$TG" impacted --csv --db "$TMP/old.sqlite" --file "$UTIL_REL"
expect_rc "old index impacted succeeds" 0 "$RC"
expect_eq "old index format is still 1" "1" "$(q "$TMP/old.sqlite" "SELECT v FROM meta WHERE k='format_version'")"
expect_eq "default output has no module tag" "org.dspace.core.ContextTest.testOne" "$(OUT)"

run "$TG" impacted --csv --with-module --db "$TMP/old.sqlite" --file "$UTIL_REL"
expect_rc "old index accepted with --with-module (no exit 3)" 0 "$RC"
expect_line "old index tags the test with no module" \
  $'-\torg.dspace.core.ContextTest.testOne' "$(OUT)"

# ---------------------------------------------------------------------------
# 2. module present for UT and IT FQCNs, aggregate carries it
# ---------------------------------------------------------------------------
# DupTest exists in BOTH modules (same FQCN compiled twice): test_modules must
# keep one row per module, never collapse to one.
make_index "$TMP/mod-api.sqlite" dspace-api \
  "INSERT INTO cov_test VALUES(0,'org.dspace.core.ContextTest.testOne');
   INSERT INTO cov_test VALUES(1,'org.dspace.shared.DupTest.testX');
   INSERT INTO cov_class VALUES(0,'org.dspace.shared.Util');
   INSERT INTO cov_data VALUES(0, x'$(mkblob 0 1 1 1 1 1)');"
add_module "$TMP/mod-api.sqlite" org.dspace.core.ContextTest dspace-api
add_module "$TMP/mod-api.sqlite" org.dspace.shared.DupTest dspace-api

make_index "$TMP/mod-web.sqlite" dspace-server-webapp \
  "INSERT INTO cov_test VALUES(0,'org.dspace.web.WebIT.testIt');
   INSERT INTO cov_test VALUES(1,'org.dspace.shared.DupTest.testX');
   INSERT INTO cov_class VALUES(0,'org.dspace.shared.Util');
   INSERT INTO cov_data VALUES(0, x'$(mkblob 0 1 1 1 1 1)');
   INSERT INTO cov_class VALUES(1,'org.dspace.web.WebController');
   INSERT INTO cov_data VALUES(1, x'$(mkblob 0 1 1)');
   INSERT INTO class_refs VALUES('org.dspace.web.WebController','org.dspace.api.ApiService','reference');"
add_module "$TMP/mod-web.sqlite" org.dspace.web.WebIT dspace-server-webapp
add_module "$TMP/mod-web.sqlite" org.dspace.shared.DupTest dspace-server-webapp

run "$TG" aggregate --out "$TMP/root.sqlite" \
  --db "$TMP/mod-api.sqlite" --db2 "$TMP/mod-web.sqlite"
expect_rc "aggregate accepts module-aware shards" 0 "$RC"
expect_eq "aggregate keeps format 1" "1" "$(q "$TMP/root.sqlite" "SELECT v FROM meta WHERE k='format_version'")"
expect_eq "aggregate keeps the api module row" "dspace-api" \
  "$(q "$TMP/root.sqlite" "SELECT module FROM test_modules WHERE test='org.dspace.core.ContextTest'")"
expect_eq "aggregate keeps the webapp module row" "dspace-server-webapp" \
  "$(q "$TMP/root.sqlite" "SELECT module FROM test_modules WHERE test='org.dspace.web.WebIT'")"

run "$TG" impacted --csv --with-module --db "$TMP/root.sqlite" --file "$UTIL_REL"
expect_rc "aggregate impacted succeeds" 0 "$RC"
expect_line "UT FQCN carries its module" \
  $'dspace-api\torg.dspace.core.ContextTest.testOne' "$(OUT)"
expect_line "IT FQCN carries its module" \
  $'dspace-server-webapp\torg.dspace.web.WebIT.testIt' "$(OUT)"
expect_line "duplicate FQCN keeps the api module" \
  $'dspace-api\torg.dspace.shared.DupTest.testX' "$(OUT)"
expect_line "duplicate FQCN keeps the webapp module" \
  $'dspace-server-webapp\torg.dspace.shared.DupTest.testX' "$(OUT)"

# ---------------------------------------------------------------------------
# 3. cross-module selection keeps the OWNING module of the selected test
# ---------------------------------------------------------------------------
run "$TG" impacted --csv --with-module --db "$TMP/root.sqlite" \
  --file "dspace-api/src/main/java/org/dspace/api/ApiService.java"
expect_rc "cross-module impacted succeeds" 0 "$RC"
expect_line "a webapp test selected by an api change keeps the webapp module" \
  $'dspace-server-webapp\torg.dspace.web.WebIT.testIt' "$(OUT)"

# ---------------------------------------------------------------------------
# 4. refine --with-module uses the same tagging
# ---------------------------------------------------------------------------
cat >"$TMP/util.diff" <<DIFF
diff --git a/$UTIL_REL b/$UTIL_REL
--- a/$UTIL_REL
+++ b/$UTIL_REL
@@ -0,0 +1,1 @@
+class Util {}
DIFF
run "$TG" refine --csv --with-module --db "$TMP/root.sqlite" --diff "$TMP/util.diff"
expect_rc "refine --with-module succeeds" 0 "$RC"
expect_line "refine tags the UT" \
  $'dspace-api\torg.dspace.core.ContextTest.testOne' "$(OUT)"
expect_line "refine tags the IT" \
  $'dspace-server-webapp\torg.dspace.web.WebIT.testIt' "$(OUT)"

# ---------------------------------------------------------------------------
# 5. aggregate from old shards stays old-shaped (no empty test_modules table)
# ---------------------------------------------------------------------------
run "$TG" aggregate --out "$TMP/old-agg.sqlite" --db "$TMP/old.sqlite"
expect_rc "aggregate accepts an old shard" 0 "$RC"
expect_eq "old-only aggregate has no test_modules table" "0" \
  "$(q "$TMP/old-agg.sqlite" "SELECT count(*) FROM sqlite_master WHERE name='test_modules'")"
expect_eq "old-only aggregate stays format 1" "1" \
  "$(q "$TMP/old-agg.sqlite" "SELECT v FROM meta WHERE k='format_version'")"

# ---------------------------------------------------------------------------
# 6. build records module identity (needs javac + the jacoco core jar)
# ---------------------------------------------------------------------------
JACOCO_CORE=""
if command -v javac >/dev/null 2>&1; then
  JACOCO_CORE="$(find "$M2/org/jacoco/org.jacoco.core" -name 'org.jacoco.core-*.jar' \
    ! -name '*-sources.jar' 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$JACOCO_CORE" ]; then
  skip "build module identity (javac or the jacoco core jar is not available)"
else
  B="$TMP/build-fixture"
  MOD="$B/api"
  mkdir -p "$MOD/src/main/java/org/dspace/api" "$MOD/src/test/java/org/dspace/api" \
    "$MOD/target/classes" "$MOD/target/test-classes" "$MOD/target/per-test" \
    "$MOD/target/test-graph"
  : >"$MOD/target/test-graph/edges.tsv"
  cat >"$MOD/src/main/java/org/dspace/api/ApiModel.java" <<'JAVA'
package org.dspace.api;
public class ApiModel {
    public static int value() {
        return 41;
    }
}
JAVA
  cat >"$MOD/src/test/java/org/dspace/api/ApiModelTest.java" <<'JAVA'
package org.dspace.api;
public class ApiModelTest {
    public static void main(String[] args) {
        ApiModel.value();
    }
}
JAVA
  cat >"$B/ExecWriter.java" <<'JAVA'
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
  B_OK=1
  javac -d "$MOD/target/classes" "$MOD/src/main/java/org/dspace/api/ApiModel.java" \
    2>"$B/javac.log" || B_OK=0
  javac -cp "$MOD/target/classes" -d "$MOD/target/test-classes" \
    "$MOD/src/test/java/org/dspace/api/ApiModelTest.java" 2>>"$B/javac.log" || B_OK=0
  javac -cp "$JACOCO_CORE" -d "$B/writer" "$B/ExecWriter.java" 2>>"$B/javac.log" || B_OK=0
  if [ "$B_OK" -eq 1 ]; then
    ok "build fixture compiles"
  else
    skip "build module identity (fixture failed to compile: $(head -2 "$B/javac.log"))"
  fi
  if [ "$B_OK" -eq 1 ]; then
    java -cp "$B/writer:$JACOCO_CORE" ExecWriter \
      "$MOD/target/per-test/org.dspace.api.ApiModelTest.testValue__1.exec" \
      org.dspace.api.ApiModelTest "$MOD/target/test-classes/org/dspace/api/ApiModelTest.class" \
      org.dspace.api.ApiModel "$MOD/target/classes/org/dspace/api/ApiModel.class"

    run "$TG" build --module "$MOD" --module-name dspace-api \
      --per-test "$MOD/target/per-test" \
      --classes "$MOD/target/classes:$MOD/target/test-classes" \
      --db "$MOD/target/test-graph/module.sqlite"
    expect_rc "build with --module-name succeeds" 0 "$RC"
    expect_eq "build records the owning module" "dspace-api" \
      "$(q "$MOD/target/test-graph/module.sqlite" \
         "SELECT module FROM test_modules WHERE test='org.dspace.api.ApiModelTest'")"
    expect_eq "build keeps format 1" "1" \
      "$(q "$MOD/target/test-graph/module.sqlite" "SELECT v FROM meta WHERE k='format_version'")"

    # Default identity: the module path relative to the working directory.
    ( cd "$B" && bash "$TG" build --module api \
        --per-test "$MOD/target/per-test" \
        --classes "$MOD/target/classes:$MOD/target/test-classes" \
        --edges "$MOD/target/test-graph/edges.tsv" \
        --db "$B/derived.sqlite" >"$TMP/out" 2>"$TMP/err" ) || true
    expect_eq "module identity defaults to the cwd-relative path" "api" \
      "$(q "$B/derived.sqlite" "SELECT module FROM test_modules WHERE test='org.dspace.api.ApiModelTest'")"

    # Nested module passed as an ABSOLUTE path from an unrelated cwd: the
    # identity must be relative to the repository root (found via .git), never
    # the directory basename - phase-module.sh passes no --module-name.
    NESTED_REPO="$TMP/fake-repo"
    NESTED="$NESTED_REPO/dspace/modules/server"
    mkdir -p "$NESTED_REPO/.git" "$NESTED/target/classes" "$NESTED/target/test-classes" \
      "$NESTED/target/per-test" "$NESTED/target/test-graph" "$TMP/elsewhere"
    cp -r "$MOD/target/classes/." "$NESTED/target/classes/"
    cp -r "$MOD/target/test-classes/." "$NESTED/target/test-classes/"
    cp "$MOD/target/per-test/"*.exec "$NESTED/target/per-test/"
    : >"$NESTED/target/test-graph/edges.tsv"
    ( cd "$TMP/elsewhere" && bash "$TG" build --module "$NESTED" \
        --per-test "$NESTED/target/per-test" \
        --classes "$NESTED/target/classes:$NESTED/target/test-classes" \
        --db "$TMP/nested.sqlite" >"$TMP/out" 2>"$TMP/err" ) || true
    expect_eq "nested module identity is repo-root relative" "dspace/modules/server" \
      "$(q "$TMP/nested.sqlite" "SELECT module FROM test_modules WHERE test='org.dspace.api.ApiModelTest'")"
  fi
fi

# ---------------------------------------------------------------------------
# 7. PlanCommand: graph rows replace the sidecars and the workflow find
# ---------------------------------------------------------------------------
find_jar() {
  find "$M2/$1" -name '*.jar' ! -name '*-sources.jar' 2>/dev/null | sort -V | tail -1
}
PLAN_CLASSES="$REPO/tools/test-graph/target/classes"
JACKSON_DB="$(find_jar com/fasterxml/jackson/core/jackson-databind)"
JACKSON_CORE="$(find_jar com/fasterxml/jackson/core/jackson-core)"
JACKSON_ANN="$(find_jar com/fasterxml/jackson/core/jackson-annotations)"
if [ ! -d "$PLAN_CLASSES" ] || [ -z "$JACKSON_DB" ] || [ -z "$JACKSON_CORE" ] || [ -z "$JACKSON_ANN" ]; then
  skip "PlanCommand module path (compile the module with mvn -f tools/test-graph/pom.xml test first)"
else
  PLAN_CP="$PLAN_CLASSES:$JACKSON_DB:$JACKSON_CORE:$JACKSON_ANN"
  INDEX_VERSION="sha256:$(printf 'module-identity' | sha256sum | cut -d' ' -f1)"
  plan() { # extra args...
    java -cp "$PLAN_CP" org.dspace.testgraph.scheduler.PlanCommand \
      --commit abc123 --index-version "$INDEX_VERSION" "$@"
  }

  # Tagged rows straight from the index: no ut-fqcn.csv/it-fqcn.csv exist here.
  run "$TG" impacted --csv --with-module --db "$TMP/root.sqlite" --file "$UTIL_REL"
  printf '%s\n' "$(OUT)" >"$TMP/selection.tsv"
  run plan --selection-graph "$TMP/selection.tsv"
  expect_rc "PlanCommand accepts graph rows without sidecars" 0 "$RC"
  expect_contains "plan has the api module row" '"module":"dspace-api"' "$(OUT)"
  expect_contains "plan has the webapp module row" '"module":"dspace-server-webapp"' "$(OUT)"
  expect_contains "plan keeps the UT class" '"testClass":"org.dspace.core.ContextTest"' "$(OUT)"
  expect_contains "plan keeps the IT class" '"testClass":"org.dspace.web.WebIT"' "$(OUT)"
  expect_eq "duplicate FQCN yields one candidate per module" "2" \
    "$(printf '%s' "$(OUT)" | grep -o '"testClass":"org.dspace.shared.DupTest"' | wc -l | tr -d ' ')"

  # The workflow's module grouping used `find`: the new path must not call it.
  mkdir -p "$TMP/nofind"
  cat >"$TMP/nofind/find" <<'SHIM'
#!/usr/bin/env bash
printf '%s\n' "$*" >>"${FINDLOC}"
exit 1
SHIM
  chmod +x "$TMP/nofind/find"
  : >"$TMP/find.log"
  FINDLOC="$TMP/find.log" PATH="$TMP/nofind:$PATH" \
    java -cp "$PLAN_CP" org.dspace.testgraph.scheduler.PlanCommand \
      --commit abc123 --index-version "$INDEX_VERSION" \
      --selection-graph "$TMP/selection.tsv" >"$TMP/out" 2>"$TMP/err"
  RC=$?
  expect_rc "PlanCommand succeeds with a failing find on PATH" 0 "$RC"
  expect_file_empty "the new plan path never invokes find" "$TMP/find.log"

  # Old index: no module rows -> sidecar fallback (documented).
  run "$TG" impacted --csv --with-module --db "$TMP/old.sqlite" --file "$UTIL_REL"
  printf '%s\n' "$(OUT)" >"$TMP/old-selection.tsv"
  printf 'org.dspace.core.ContextTest\n' >"$TMP/ut-fqcn.csv"
  : >"$TMP/it-fqcn.csv"
  run plan --selection-graph "$TMP/old-selection.tsv" \
    --selection "dspace-api:@$TMP/ut-fqcn.csv:@$TMP/it-fqcn.csv"
  expect_rc "PlanCommand accepts a moduleless graph row with sidecars" 0 "$RC"
  expect_contains "moduleless row falls back to the sidecar module" \
    '"module":"dspace-api"' "$(OUT)"

  # ... and without any sidecar the test is kept as unmapped, never dropped.
  run plan --selection-graph "$TMP/old-selection.tsv"
  expect_rc "PlanCommand accepts a moduleless graph row without sidecars" 0 "$RC"
  expect_contains "unmapped module keeps the test in the plan" \
    '"module":"unmapped"' "$(OUT)"
  expect_contains "unmapped plan keeps the test class" \
    '"testClass":"org.dspace.core.ContextTest"' "$(OUT)"
fi

# ---------------------------------------------------------------------------
echo
echo "module identity checks: $PASS passed, $FAILN failed, skipped=$SKIPPED"
if [ "$FAILN" -ne 0 ]; then
  exit 1
fi
[ "$SKIPPED" -eq 1 ] && exit 77
exit 0
