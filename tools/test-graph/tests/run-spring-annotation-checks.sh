#!/usr/bin/env bash
# Spring-annotation impact probes for the test-graph tool (MF-01, SPEC §8).
#
# Builds a throwaway multi-class fixture with javac, indexes it with the real
# `tools/test-graph/run.sh` commands (static -> config -> build -> aggregate)
# and queries the aggregated index. Per-test coverage is synthesized for real:
# every fixture test class is executed under the JaCoCo agent, so `build` reads
# genuine .exec files instead of hand-written index rows.
#
# Contract under test (one PASS/FAIL each):
#   1a  @Import(ConfigA.class)                  -> impacted --file .../ConfigA.java
#   1b  @ContextConfiguration(classes=ConfigB)  -> impacted --file .../ConfigB.java
#   1c  @SpringBootTest(classes=AppC)           -> impacted --file .../AppC.java
#   2   @ActiveProfiles("p1")                   -> impacted --property spring.profiles.active
#   3   @TestPropertySource(properties=...)     -> impacted --property my.prop
#   4   @TestPropertySource(locations=...)      -> impacted --configfile extra.properties
#   5   @DynamicPropertySource                  -> impacted --configfile other.properties
#                                                  (wildcard fallback on an arbitrary file)
#   6   ControlTest (no Spring annotation)      -> never selected by any lookup above
#
# This is a red specification until MF-01 is implemented: nothing is SKIPped.
# A missing prerequisite or a command that cannot run is a FAIL with the reason
# attached. Exit codes: 0 all assertions pass, 1 at least one fails.
#
# Contract points this suite pins down (ambiguities resolved strictly):
#   - Assertions run on the *aggregated* index. `aggregate` recomputes
#     property_impact from property_refs + class_refs, so an implementation
#     that only writes property_impact rows in `build` loses them here.
#   - @TestPropertySource(locations) must resolve classpath:extra.properties to
#     the real file, so the fixture keeps it at the standard location
#     src/test/resources/extra.properties; lookups pass the bare basename.
#   - @DynamicPropertySource is probed through --configfile on a properties file
#     no other annotation references (other.properties): the fallback must be
#     file-agnostic, not XML-only.
#
# Usage: bash tools/test-graph/tests/run-spring-annotation-checks.sh
#        KEEP=1 bash ...   keeps the mktemp fixture for debugging.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
TG="$(cd "$HERE/.." && pwd)"
RUN="$TG/run.sh"
M2="${M2:-$HOME/.m2/repository}"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/tg-spring-annotations.XXXXXX")"
FIXTURE="$WORK/fixture"
TG_OUT="$WORK/index"
PER_TEST="$WORK/per-test"
LOG="$WORK/setup.log"
KEEP="${KEEP:-0}"

cleanup() {
  if [ "$KEEP" = "1" ]; then
    printf 'fixture kept at %s\n' "$WORK"
  else
    rm -rf "$WORK"
  fi
}
trap cleanup EXIT

PASS=0
FAILN=0
ok() { PASS=$((PASS + 1)); printf 'PASS %s\n' "$1"; }
no() {
  FAILN=$((FAILN + 1))
  printf 'FAIL %s\n' "$1"
  if [ -n "${2:-}" ]; then printf '     %s\n' "$2"; fi
}

# ------------------------------------------------------------------ setup
SETUP_ERR=""
setup_fail() { SETUP_ERR="$1"; printf 'SETUP FAIL: %s\n' "$1" >&2; }
run_step() { # label command...
  local label="$1"
  shift
  if "$@" >>"$LOG" 2>&1; then return 0; fi
  setup_fail "$label failed (tail of $LOG: $(tail -n 5 "$LOG" 2>/dev/null | tr '\n' ' '))"
  return 1
}

make_fixture() {
  mkdir -p \
    "$FIXTURE/src/main/java/org/dspace/tgfixture" \
    "$FIXTURE/src/main/java/org/springframework/context/annotation" \
    "$FIXTURE/src/main/java/org/springframework/test/context" \
    "$FIXTURE/src/main/java/org/springframework/boot/test/context" \
    "$FIXTURE/src/test/java/org/dspace/tgfixture" \
    "$FIXTURE/src/main/resources" \
    "$FIXTURE/src/test/resources" \
    "$FIXTURE/target/classes" \
    "$FIXTURE/target/test-classes" \
    "$TG_OUT" \
    "$PER_TEST"

  # Plain configuration targets: never instantiated by a test, so they can only
  # be selected through an annotation edge, never through runtime coverage.
  cat >"$FIXTURE/src/main/java/org/dspace/tgfixture/ConfigA.java" <<'JAVA'
package org.dspace.tgfixture;

public class ConfigA {
    public ConfigA() { }
}
JAVA
  cat >"$FIXTURE/src/main/java/org/dspace/tgfixture/ConfigB.java" <<'JAVA'
package org.dspace.tgfixture;

public class ConfigB {
    public ConfigB() { }
}
JAVA
  cat >"$FIXTURE/src/main/java/org/dspace/tgfixture/AppC.java" <<'JAVA'
package org.dspace.tgfixture;

public class AppC {
    public AppC() { }
}
JAVA

  # Minimal Spring annotation stubs with the real FQCNs and attribute names.
  cat >"$FIXTURE/src/main/java/org/springframework/context/annotation/Import.java" <<'JAVA'
package org.springframework.context.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Import {
    Class<?>[] value();
}
JAVA
  cat >"$FIXTURE/src/main/java/org/springframework/test/context/ContextConfiguration.java" <<'JAVA'
package org.springframework.test.context;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ContextConfiguration {
    Class<?>[] classes() default {};
}
JAVA
  cat >"$FIXTURE/src/main/java/org/springframework/boot/test/context/SpringBootTest.java" <<'JAVA'
package org.springframework.boot.test.context;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface SpringBootTest {
    Class<?>[] classes() default {};
}
JAVA
  cat >"$FIXTURE/src/main/java/org/springframework/test/context/ActiveProfiles.java" <<'JAVA'
package org.springframework.test.context;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ActiveProfiles {
    String[] value() default {};
}
JAVA
  cat >"$FIXTURE/src/main/java/org/springframework/test/context/TestPropertySource.java" <<'JAVA'
package org.springframework.test.context;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface TestPropertySource {
    String[] properties() default {};

    String[] locations() default {};
}
JAVA
  cat >"$FIXTURE/src/main/java/org/springframework/test/context/DynamicPropertySource.java" <<'JAVA'
package org.springframework.test.context;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface DynamicPropertySource {
}
JAVA
  cat >"$FIXTURE/src/main/java/org/springframework/test/context/DynamicPropertyRegistry.java" <<'JAVA'
package org.springframework.test.context;

public interface DynamicPropertyRegistry {
    void add(String name, Object value);
}
JAVA

  # One test class per annotation, plus an unannotated control. The main
  # methods are empty on purpose: the class itself is covered, the config
  # classes it names in annotations are not.
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/ImportAwareTest.java" <<'JAVA'
package org.dspace.tgfixture;

import org.springframework.context.annotation.Import;

@Import(ConfigA.class)
public class ImportAwareTest {
    public static void main(String[] args) { }
}
JAVA
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/ContextConfigTest.java" <<'JAVA'
package org.dspace.tgfixture;

import org.springframework.test.context.ContextConfiguration;

@ContextConfiguration(classes = ConfigB.class)
public class ContextConfigTest {
    public static void main(String[] args) { }
}
JAVA
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/SpringBootAppTest.java" <<'JAVA'
package org.dspace.tgfixture;

import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(classes = AppC.class)
public class SpringBootAppTest {
    public static void main(String[] args) { }
}
JAVA
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/ActiveProfilesTest.java" <<'JAVA'
package org.dspace.tgfixture;

import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("p1")
public class ActiveProfilesTest {
    public static void main(String[] args) { }
}
JAVA
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/PropertySourcePropsTest.java" <<'JAVA'
package org.dspace.tgfixture;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {"my.prop=x"})
public class PropertySourcePropsTest {
    public static void main(String[] args) { }
}
JAVA
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/PropertySourceLocationsTest.java" <<'JAVA'
package org.dspace.tgfixture;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(locations = "classpath:extra.properties")
public class PropertySourceLocationsTest {
    public static void main(String[] args) { }
}
JAVA
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/DynamicPropertyTest.java" <<'JAVA'
package org.dspace.tgfixture;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

public class DynamicPropertyTest {
    @DynamicPropertySource
    static void register(DynamicPropertyRegistry registry) {
        registry.add("dynamic.prop", "1");
    }

    public static void main(String[] args) { }
}
JAVA
  cat >"$FIXTURE/src/test/java/org/dspace/tgfixture/ControlTest.java" <<'JAVA'
package org.dspace.tgfixture;

public class ControlTest {
    public static void main(String[] args) { }
}
JAVA

  # extra.properties is the @TestPropertySource location (standard classpath
  # spot); other.properties is referenced by no annotation and is the
  # @DynamicPropertySource wildcard probe.
  printf 'my.prop=x\n' >"$FIXTURE/src/test/resources/extra.properties"
  printf 'other.key=1\n' >"$FIXTURE/src/main/resources/other.properties"
  cat >"$FIXTURE/src/main/resources/spring-context.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<beans>
  <bean id="appC" class="org.dspace.tgfixture.AppC"/>
</beans>
XML
}

compile_fixture() {
  local -a src=()
  mapfile -t src < <(find "$FIXTURE/src/main/java" -name '*.java' | sort)
  run_step "javac main sources" javac -d "$FIXTURE/target/classes" "${src[@]}" || return 1
  mapfile -t src < <(find "$FIXTURE/src/test/java" -name '*.java' | sort)
  run_step "javac test sources" javac -cp "$FIXTURE/target/classes" \
    -d "$FIXTURE/target/test-classes" "${src[@]}" || return 1
}

pick_newest() { # dir pattern
  find "$1" -name "$2" ! -name '*-sources.jar' 2>/dev/null | sort -V | tail -1
}

make_coverage() {
  local core agent version
  core="$(pick_newest "$M2/org/jacoco/org.jacoco.core" 'org.jacoco.core-*.jar')"
  version="$(basename "${core:-org.jacoco.core-0.jar}" | sed 's/^org\.jacoco\.core-//; s/\.jar$//')"
  agent="$M2/org/jacoco/org.jacoco.agent/$version/org.jacoco.agent-$version-runtime.jar"
  [ -f "$agent" ] || agent="$(pick_newest "$M2/org/jacoco/org.jacoco.agent" 'org.jacoco.agent-*-runtime.jar')"
  if [ -z "$agent" ] || [ ! -f "$agent" ]; then
    setup_fail "no JaCoCo agent runtime jar in $M2 (needed to synthesize per-test coverage; run: mvn dependency:get -Dartifact=org.jacoco:org.jacoco.agent:0.8.15:jar:runtime)"
    return 1
  fi

  local t
  for t in ImportAwareTest ContextConfigTest SpringBootAppTest ActiveProfilesTest \
           PropertySourcePropsTest PropertySourceLocationsTest DynamicPropertyTest ControlTest; do
    if ! java -javaagent:"$agent=destfile=$PER_TEST/org.dspace.tgfixture.$t.main__1.exec,append=false" \
        -cp "$FIXTURE/target/classes:$FIXTURE/target/test-classes" \
        "org.dspace.tgfixture.$t" >>"$LOG" 2>&1; then
      setup_fail "running fixture test $t under the JaCoCo agent failed"
      return 1
    fi
  done
}

build_index() {
  run_step "static" bash "$RUN" static --module "$FIXTURE" --out "$TG_OUT/edges.tsv" || return 1
  run_step "config" bash "$RUN" config --module "$FIXTURE" --out "$TG_OUT" || return 1
  run_step "build" bash "$RUN" build --module "$FIXTURE" \
    --per-test "$PER_TEST" \
    --edges "$TG_OUT/edges.tsv" \
    --config "$TG_OUT" \
    --db "$TG_OUT/module-index.sqlite" \
    --classes "$FIXTURE/target/classes:$FIXTURE/target/test-classes" || return 1
  run_step "aggregate" bash "$RUN" aggregate \
    --out "$TG_OUT/root-index.sqlite" \
    --db "$TG_OUT/module-index.sqlite" || return 1
}

# ------------------------------------------------------------------ lookups
lookup() { # id args...
  local id="$1"
  shift
  local out="$WORK/sel-$id.txt"
  local rc=0
  : >"$out"
  bash "$RUN" impacted --db "$TG_OUT/root-index.sqlite" --csv "$@" \
    >"$out" 2>"$WORK/sel-$id.err" || rc=$?
  if [ "$rc" -ne 0 ]; then
    printf '__LOOKUP_FAILED__ rc=%s\n' "$rc" >>"$out"
    cat "$WORK/sel-$id.err" >>"$out" 2>/dev/null
  fi
}

make_lookups() {
  lookup file-ConfigA --file "$FIXTURE/src/main/java/org/dspace/tgfixture/ConfigA.java"
  lookup file-ConfigB --file "$FIXTURE/src/main/java/org/dspace/tgfixture/ConfigB.java"
  lookup file-AppC --file "$FIXTURE/src/main/java/org/dspace/tgfixture/AppC.java"
  lookup prop-profiles --property spring.profiles.active
  lookup prop-myprop --property my.prop
  lookup cfg-extra --configfile extra.properties
  lookup cfg-other --configfile other.properties
}

# --------------------------------------------------------------- assertions
selection() { head -c 400 "$WORK/sel-$1.txt" 2>/dev/null | tr '\n' ' '; }

assert_selects() { # id sel-id expected-class
  local id="$1" sel="$WORK/sel-$2.txt" expected="$3"
  if [ -n "$SETUP_ERR" ]; then no "$id" "not evaluated: $SETUP_ERR"; return; fi
  if grep -qF '__LOOKUP_FAILED__' "$sel"; then
    no "$id" "impacted lookup failed: $(selection "$2")"
    return
  fi
  if grep -qF "$expected" "$sel"; then
    ok "$id"
  else
    no "$id" "expected $expected; selection: $(selection "$2")"
  fi
}

assert_control() {
  if [ -n "$SETUP_ERR" ]; then no "6" "not evaluated: $SETUP_ERR"; return; fi
  local bad="" id sel
  for id in file-ConfigA file-ConfigB file-AppC prop-profiles prop-myprop cfg-extra cfg-other; do
    sel="$WORK/sel-$id.txt"
    if grep -qF '__LOOKUP_FAILED__' "$sel"; then
      bad="$bad $id(lookup failed)"
    elif grep -qF 'ControlTest' "$sel"; then
      bad="$bad $id"
    fi
  done
  if [ -z "$bad" ]; then
    ok "6"
  else
    no "6" "ControlTest unexpectedly selected by:$bad"
  fi
}

refine_smoke() {
  if [ -n "$SETUP_ERR" ]; then no "refine-smoke" "not evaluated: $SETUP_ERR"; return; fi
  cat >"$WORK/ConfigA.diff" <<'DIFF'
diff --git a/src/main/java/org/dspace/tgfixture/ConfigA.java b/src/main/java/org/dspace/tgfixture/ConfigA.java
--- a/src/main/java/org/dspace/tgfixture/ConfigA.java
+++ b/src/main/java/org/dspace/tgfixture/ConfigA.java
@@ -1,3 +1,3 @@
 package org.dspace.tgfixture;
 
-public class ConfigA { public ConfigA() { } }
+public class ConfigA { public ConfigA() { /* changed */ } }
DIFF
  local rc=0
  bash "$RUN" refine --db "$TG_OUT/root-index.sqlite" --diff "$WORK/ConfigA.diff" \
    --classes "$FIXTURE/target/classes:$FIXTURE/target/test-classes" \
    >"$WORK/refine.out" 2>"$WORK/refine.err" || rc=$?
  if [ "$rc" -ne 0 ]; then
    no "refine-smoke" "refine exited $rc: $(head -c 400 "$WORK/refine.err" | tr '\n' ' ')"
    return
  fi
  # Not part of the 1-6 contract: refine narrows by covered lines, and an
  # annotation-only edge has no line in common with the changed class. The
  # smoke check only requires the command to accept an annotation-shaped index.
  printf 'INFO refine --diff ConfigA.java -> %s\n' \
    "$(head -c 400 "$WORK/refine.out" | tr '\n' ' ')"
}

# ---------------------------------------------------------------------- main
make_fixture
if [ ! -f "$RUN" ]; then
  setup_fail "missing $RUN"
else
  compile_fixture && make_coverage && build_index
fi
if [ -z "$SETUP_ERR" ]; then
  make_lookups
fi

assert_selects 1a file-ConfigA ImportAwareTest
assert_selects 1b file-ConfigB ContextConfigTest
assert_selects 1c file-AppC SpringBootAppTest
assert_selects 2 prop-profiles ActiveProfilesTest
assert_selects 3 prop-myprop PropertySourcePropsTest
assert_selects 4 cfg-extra PropertySourceLocationsTest
assert_selects 5 cfg-other DynamicPropertyTest
assert_control
refine_smoke

printf '\n== summary: %d passed, %d failed\n' "$PASS" "$FAILN"
if [ "$FAILN" -ne 0 ]; then
  printf 'RESULT: FAIL\n'
  exit 1
fi
printf 'RESULT: PASS\n'
exit 0
