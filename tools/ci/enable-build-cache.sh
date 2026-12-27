#!/usr/bin/env bash
# Enable the Maven build-cache extension for compile/package restores.
#
# The cache is restore-only in PR/weekly consumers and saved by the weekly
# `impact-index.yml` assemble job with a run-scoped key. Surefire and Failsafe
# are in executionControl/runAlways: test execution is never cached; only
# compile/package outputs are reused. The generated .mvn/extensions.xml is
# CI-only and never committed.
#
# Uses Maven already available on PATH (the mvnd wrapper when installed).
set -euo pipefail

REPO="${GITHUB_WORKSPACE:-$(pwd)}"
cd "$REPO"
TMP_ROOT="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
CFG_DIR="$TMP_ROOT/build-cache-config"
CFG="$CFG_DIR/maven-build-cache-config.xml"
M2="${MAVEN_USER_HOME:-$HOME/.m2}/repository"
EXT_JAR="$M2/org/apache/maven/extensions/maven-build-cache-extension/1.2.3/maven-build-cache-extension-1.2.3.jar"

mkdir -p .mvn "$CFG_DIR"

# Fetch the extension before enabling it in extensions.xml: Maven resolves
# core extensions before executing the requested goal, so the jar must exist
# in the local repository first when the runner's Maven cache is cold.
if [ ! -f "$EXT_JAR" ]; then
  echo "Fetching maven-build-cache-extension 1.2.3..."
  mvn -B -V dependency:get \
    -Dartifact=org.apache.maven.extensions:maven-build-cache-extension:1.2.3
fi

cat > "$REPO/.mvn/extensions.xml" <<'EOF'
<extensions xmlns="http://maven.apache.org/EXTENSIONS/1.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://maven.apache.org/EXTENSIONS/1.0.0 https://maven.apache.org/xsd/core-extensions-1.0.0.xsd">
    <extension>
        <groupId>org.apache.maven.extensions</groupId>
        <artifactId>maven-build-cache-extension</artifactId>
        <version>1.2.3</version>
    </extension>
</extensions>
EOF

cat > "$CFG" <<'EOF'
<cache xmlns="http://maven.apache.org/BUILD-CACHE-CONFIG/1.2.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://maven.apache.org/BUILD-CACHE-CONFIG/1.2.0 https://maven.apache.org/xsd/build-cache-config-1.2.0.xsd">
    <configuration>
        <enabled>true</enabled>
    </configuration>
    <executionControl>
        <runAlways>
            <plugins>
                <plugin artifactId="maven-surefire-plugin"/>
                <plugin artifactId="maven-failsafe-plugin"/>
            </plugins>
        </runAlways>
    </executionControl>
</cache>
EOF

BASE_OPTS="${MAVEN_OPTS:--Xmx2048M}"
case " $BASE_OPTS " in
  *" -Xmx"*) ;;
  *) BASE_OPTS="$BASE_OPTS -Xmx2048M" ;;
esac
# Put the cache properties in .mvn/maven.config (not only MAVEN_OPTS):
# mvnd's daemon does not inherit client-JVM system properties, while
# maven.config is read by both Maven and mvnd and forwarded to the build.
touch "$REPO/.mvn/maven.config"
if ! grep -q 'maven.build.cache.configPath=' "$REPO/.mvn/maven.config"; then
  printf '%s\n' "-Dmaven.build.cache.configPath=$CFG" >> "$REPO/.mvn/maven.config"
fi
if ! grep -q 'maven.build.cache.location=' "$REPO/.mvn/maven.config"; then
  printf '%s\n' "-Dmaven.build.cache.location=$HOME/.m2/build-cache" >> "$REPO/.mvn/maven.config"
fi

BASE_OPTS="${MAVEN_OPTS:--Xmx2048M}"
case " $BASE_OPTS " in
  *" -Xmx"*) ;;
  *) BASE_OPTS="$BASE_OPTS -Xmx2048M" ;;
esac
ENV_LINE="MAVEN_OPTS=$BASE_OPTS -Dmaven.build.cache.configPath=$CFG -Dmaven.build.cache.location=$HOME/.m2/build-cache"
if [ -n "${GITHUB_ENV:-}" ]; then
  echo "$ENV_LINE" >> "$GITHUB_ENV"
else
  echo "$ENV_LINE"
fi

# The extension was added after the dependency:get above started a daemon.
# Stop it once so the next build starts with .mvn/extensions.xml loaded.
if [ -x "$TMP_ROOT/mvnd-1.1.0/bin/mvnd" ]; then
  "$TMP_ROOT/mvnd-1.1.0/bin/mvnd" --stop >/dev/null 2>&1 || true
elif command -v mvnd >/dev/null 2>&1; then
  mvnd --stop >/dev/null 2>&1 || true
fi
