#!/usr/bin/env bash
# install-tck.sh — downloads the official Jakarta Transactions 2.0 TCK from the Eclipse Foundation and installs it.
#
# The Jakarta Transactions 2.0 TCK is a historical "standalone TCK" (Sun-style tsharness), not a jar Surefire can
# scan:
#   transactions-tck/
#     bin/                                  invocation scripts (tsant, ts.jte, ...)
#     lib/jtatck.jar                        THE TCK tests
#     lib/{sigtest,tsharness,javatest}.jar  the Sun harness
#     src/, doc/                            fixtures and the official procedure
#
# This script does TWO things:
#   1. Installs `jtatck.jar` into the local Maven repository the run script reads, as
#      `jakarta.transaction:jakarta.transaction-tck:<version>`, and the harness jars as
#      `io.vidocq.jakartaee.mansart:mansart-tck-<name>:<version>`, so that a Maven build can declare them (useful if a
#      Surefire / Arquillian wrapper is written later).
#   2. Keeps the unpacked TCK tree in `.tck-cache/transactions-tck/` of mansart-transactions/: `bin/tsant` runs the
#      official suite from that tree.
#
# Usage:
#   ./install-tck.sh            install if missing
#   ./install-tck.sh --force    install again even if present
#   ./install-tck.sh --verify   only check that everything is in place
#
# Environment:
#   TCK_LOCAL_REPOSITORY   The local repository the jars are installed into (default: .tck-repository in the Mansart
#                          folder, the one mansart-transactions-tck/run-official-tck-transactions-2.0.sh reads),
#                          above ~/.m2/repository, which is only read (BUG-20261123-57). A jtatck.jar an older
#                          install left in ~/.m2/repository counts as installed.
#   TCK_URL                URL of the bundle (default: the Eclipse Foundation's; a file:// URL works for a mirror)
#   TCK_VER                version, default 2.0.1
#   TCK_SHA256             SHA-256 of the bundle. Default: the one Eclipse publishes next to the 2.0.1 bundle; for
#                          another version, the .sha256 file next to an http(s) TCK_URL.

set -euo pipefail
cd "$(dirname "$0")"

MODE="${1:-install}"
DEFAULT_VER=2.0.1
TCK_VER="${TCK_VER:-$DEFAULT_VER}"
TCK_URL="${TCK_URL:-https://download.eclipse.org/jakartaee/transactions/2.0/jakarta-transactions-tck-${TCK_VER}.zip}"
if [ -z "${TCK_SHA256:-}" ] && [ "$TCK_VER" = "$DEFAULT_VER" ]; then
    TCK_SHA256=5655dd55f23cbc883a4fbc95edd543857b41b24cbd42a3a5fe2d3b1f91c6e27c
fi

LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$(cd .. && pwd)/.tck-repository}"
SHARED_REPOSITORY="$HOME/.m2/repository"
REPOSITORY_ARGS=("-Dmaven.repo.local=$LOCAL_REPOSITORY" "-Dmaven.repo.local.tail=$SHARED_REPOSITORY")
TCK_JAR_PATH="jakarta/transaction/jakarta.transaction-tck/${TCK_VER}/jakarta.transaction-tck-${TCK_VER}.jar"
TCK_CACHE_DIR="$(pwd)/.tck-cache"
TCK_EXTRACTED_DIR="$TCK_CACHE_DIR/transactions-tck"

verify() {
    local ok=0
    if [ -f "$LOCAL_REPOSITORY/$TCK_JAR_PATH" ]; then
        echo "OK      jtatck.jar installed: $LOCAL_REPOSITORY/$TCK_JAR_PATH"
    elif [ -f "$SHARED_REPOSITORY/$TCK_JAR_PATH" ]; then
        echo "OK      jtatck.jar installed: $SHARED_REPOSITORY/$TCK_JAR_PATH"
    else
        echo "MISSING jtatck.jar (expected: $LOCAL_REPOSITORY/$TCK_JAR_PATH)"
        ok=1
    fi
    if [ -d "$TCK_EXTRACTED_DIR/lib" ]; then
        echo "OK      unpacked TCK tree: $TCK_EXTRACTED_DIR"
    else
        echo "MISSING unpacked TCK tree (expected: $TCK_EXTRACTED_DIR)"
        ok=1
    fi
    return $ok
}

case "$MODE" in
    --verify|-v) verify; exit $? ;;
    --force|-f)  FORCE=1 ;;
    install|"")  FORCE=0 ;;
    -h|--help)
        sed -n '2,32p' "$0"; exit 0 ;;
    *)
        echo "Usage: $0 [install|--force|--verify]"; exit 64 ;;
esac

if [ "$FORCE" = "0" ] && verify >/dev/null 2>&1; then
    verify
    echo "   (already installed, --force to install again)"
    exit 0
fi

sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo ">>> Downloading the Jakarta Transactions ${TCK_VER} TCK"
echo "    URL: $TCK_URL"
if ! curl -fsSL --retry 3 --retry-delay 2 -o "$TMP/tck.zip" "$TCK_URL"; then
    cat <<EOF

═══════════════════════════════════════════════════════════════════
  Download failed.

  The bundle is published on https://jakarta.ee/specifications/transactions/2.0/.
  Download it by hand, then: TCK_URL=file:///path/to/the.zip $0 --force
═══════════════════════════════════════════════════════════════════
EOF
    exit 1
fi

if [ -z "${TCK_SHA256:-}" ] && [[ "$TCK_URL" == http* ]]; then
    TCK_SHA256="$(curl -fsSL "$TCK_URL.sha256" | tr -d '[:space:]' | cut -c1-64)"
fi
if [ -n "${TCK_SHA256:-}" ]; then
    actual="$(sha256 "$TMP/tck.zip")"
    if [ "$actual" != "$TCK_SHA256" ]; then
        echo "SHA-256 mismatch for $TCK_URL: expected $TCK_SHA256, got $actual" >&2
        exit 1
    fi
    echo ">>> SHA-256 verified ($actual)"
else
    echo ">>> No SHA-256 to check the bundle against (TCK_SHA256 unset, TCK_URL not http)"
fi

echo ">>> Unpacking"
unzip -q -o "$TMP/tck.zip" -d "$TMP"

# The Eclipse zip holds a `transactions-tck/` root: it is moved into .tck-cache/.
SRC=$(find "$TMP" -maxdepth 2 -type d -name 'transactions-tck' | head -1)
if [ -z "$SRC" ]; then
    echo "No transactions-tck/ folder in the zip. Content:"
    find "$TMP" -maxdepth 3 -type d | sed 's/^/     /'
    exit 1
fi

mkdir -p "$TCK_CACHE_DIR"
rm -rf "$TCK_EXTRACTED_DIR"
mv "$SRC" "$TCK_EXTRACTED_DIR"
echo ">>> Unpacked TCK tree: $TCK_EXTRACTED_DIR"

JTA_JAR="$TCK_EXTRACTED_DIR/lib/jtatck.jar"
if [ ! -f "$JTA_JAR" ]; then
    echo "No lib/jtatck.jar in the unpacked TCK:"
    ls -la "$TCK_EXTRACTED_DIR/lib/" 2>&1 | sed 's/^/     /' || true
    exit 1
fi

echo ">>> Installing jakarta.transaction:jakarta.transaction-tck:${TCK_VER} into $LOCAL_REPOSITORY"
mvn -q -B -ntp "${REPOSITORY_ARGS[@]}" install:install-file \
    -Dfile="$JTA_JAR" \
    -DgroupId=jakarta.transaction \
    -DartifactId=jakarta.transaction-tck \
    -Dversion="${TCK_VER}" \
    -Dpackaging=jar \
    -DcreateChecksum=true

# The tsharness auxiliaries, installed under io.vidocq.jakartaee.mansart:mansart-tck-* so that a Maven wrapper can reach
# them, without polluting the Jakarta namespace.
for JAR in "$TCK_EXTRACTED_DIR/lib"/{tsharness,sigtest,javatest}.jar; do
    [ -f "$JAR" ] || continue
    NAME=$(basename "$JAR" .jar)
    echo "    + harness jar: $NAME"
    mvn -q -B -ntp "${REPOSITORY_ARGS[@]}" install:install-file \
        -Dfile="$JAR" \
        -DgroupId=io.vidocq.jakartaee.mansart \
        -DartifactId="mansart-tck-${NAME}" \
        -Dversion="${TCK_VER}" \
        -Dpackaging=jar || true
done

echo ""
verify || true
echo ""
echo ">>> Full suite: see doc/ in $TCK_EXTRACTED_DIR for the tsharness procedure."
