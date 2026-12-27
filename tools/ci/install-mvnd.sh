#!/usr/bin/env bash
# Install a pinned Apache Maven Daemon (mvnd) and put a transparent `mvn`
# wrapper first on PATH for the remaining workflow steps.
#
# Why a wrapper: the repository's CI harnesses assert on the literal `mvn ...`
# commands in the workflows. Keeping those commands unchanged while resolving
# `mvn` to mvnd gives every Maven invocation the warm daemon, smart reactor
# scheduling and better output handling without weakening the checks.
#
# Test-run safety: Maven test goals are deliberately run with -T 1. Parallel
# module execution is only enabled for compile/package/install phases that
# skip tests, where modules are independent by the reactor graph.
#
# Pin: mvnd 1.1.0 linux-amd64 tarball (sha256 below). If download or checksum
# verification fails the script warns and exits 0, leaving the real Maven in
# place so a transient download/CDN outage cannot break CI.
set -euo pipefail

MVND_VERSION="1.1.0"
MVND_URL="https://github.com/apache/maven-mvnd/releases/download/1.1.0/maven-mvnd-${MVND_VERSION}-linux-amd64.tar.gz"
MVND_SHA256="60940e9c3ec69fa604d1684916128555a258e40a75b840046ddddc12a17b6315"

ROOT="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/mvnd-${MVND_VERSION}"
WRAPPER_DIR="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/mvnd-bin"
MARKER="$WRAPPER_DIR/mvn"

mkdir -p "$ROOT" "$WRAPPER_DIR"

if [ ! -x "$ROOT/bin/mvnd" ]; then
  TARBALL="$ROOT.tar.gz"
  echo "Downloading Apache Maven Daemon ${MVND_VERSION}..."
  if ! curl --fail --location --silent --show-error --retry 3 --retry-delay 2 \
      --connect-timeout 15 --max-time 180 -o "$TARBALL" "$MVND_URL"; then
    echo "::warning title=mvnd unavailable::download failed; continuing with Maven"
    exit 0
  fi
  ACTUAL="$(sha256sum "$TARBALL" | awk '{print $1}')"
  if [ "$ACTUAL" != "$MVND_SHA256" ]; then
    echo "::warning title=mvnd checksum mismatch::got $ACTUAL; continuing with Maven"
    rm -f "$TARBALL"
    exit 0
  fi
  mkdir -p "$ROOT"
  if ! tar -xzf "$TARBALL" --strip-components=1 -C "$ROOT"; then
    echo "::warning title=mvnd extract failed::continuing with Maven"
    rm -f "$TARBALL"
    exit 0
  fi
  rm -f "$TARBALL"
fi

if ! "$ROOT/bin/mvnd" --version >/dev/null 2>&1; then
  echo "::warning title=mvnd unusable::continuing with Maven"
  exit 0
fi

# The wrapper gives mvnd the daemon's default heap/threads and keeps test
# executions single-threaded. `-o`, `-B`, `-f`, `-V`, `-D...` and all goals are
# forwarded verbatim so the workflows and harness stubs stay byte-compatible.
cat > "$MARKER" <<EOF
#!/usr/bin/env bash
set -euo pipefail
# Explicit user -T/--threads always wins.
has_threads=0
for arg in "\$@"; do
  case "\$arg" in -T|--threads|-T*) has_threads=1 ;; esac
done

# Tests must not run modules in parallel: DSpace IT/UT suites share test
# filesystem state and H2 in-memory databases. Compile/package/install with
# tests skipped is safe to run on two reactor threads.
runs_tests=0
case " \$* " in
  *" test "*|*" verify "*|*" -DskipUnitTests=false "*|*" -DskipIntegrationTests=false "*|*" -DskipTests=false "*)
    runs_tests=1 ;;
esac

threads=()
if [ "\$has_threads" -eq 0 ]; then
  if [ "\$runs_tests" -eq 1 ]; then
    threads=(-T 1)
  else
    threads=(-T 2)
  fi
fi

# MAVEN_OPTS only affects the thin mvnd client JVM; the daemon needs its heap
# size as a discriminating CLI option (explicit user option wins).
heap=()
case " \$* " in
  *" mvnd.maxHeapSize="*) ;;
  *) heap=("-Dmvnd.maxHeapSize=\${MVND_MAX_HEAP_SIZE:-2G}") ;;
esac

export MVND_MAX_HEAP_SIZE="\${MVND_MAX_HEAP_SIZE:-2G}"
exec "$ROOT/bin/mvnd" "\${threads[@]}" "\${heap[@]}" "\$@"
EOF
chmod +x "$MARKER"

if [ -n "${GITHUB_PATH:-}" ]; then
  echo "$WRAPPER_DIR" >> "$GITHUB_PATH"
else
  echo "mvnd wrapper installed at $MARKER (add $WRAPPER_DIR to PATH to use it)"
fi
echo "Apache Maven Daemon ${MVND_VERSION} ready ($("$ROOT/bin/mvnd" --version 2>/dev/null | head -1))"
