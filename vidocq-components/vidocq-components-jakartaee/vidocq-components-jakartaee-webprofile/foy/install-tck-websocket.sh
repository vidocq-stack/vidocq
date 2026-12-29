#!/usr/bin/env bash
# install-tck-websocket.sh — downloads the official Jakarta WebSocket 2.2 TCK from the Eclipse Foundation and installs
# its two jars into the local Maven repository run-official-tck-websocket2.2.sh reads:
#   jakarta.tck:websocket-tck-common:2.2.0-eclipse, jakarta.tck:websocket-tck-spec-tests:2.2.0-eclipse.
#
# Maven Central has both jars at 2.2.0, built without the web.xml, service and signature files the tests read: seven
# classes do not deploy with them. The version differs here so that a build never takes the one for the other.
#
# Usage:
#   ./install-tck-websocket.sh            install if missing (idempotent)
#   ./install-tck-websocket.sh --force    download and install again
#   ./install-tck-websocket.sh --verify   only check that the jars are in place (exit 1 otherwise)
#
# Environment:
#   TCK_LOCAL_REPOSITORY   The local repository the jars are installed into (default: .tck-repository in this folder),
#                          above ~/.m2/repository, which is only read (BUG-20261123-57)
#   TCK_WEBSOCKET_URL      URL of the bundle (a file:// URL works for an offline copy)
#   TCK_WEBSOCKET_SHA256   SHA-256 of the bundle (default: the one Eclipse publishes for 2.2.0)

set -euo pipefail
case "${1:-}" in -h|--help) sed -n '2,18p' "$0"; exit 0 ;; esac
cd "$(dirname "$0")"

BUNDLE_VER=2.2.0
LOCAL_VER="$BUNDLE_VER-eclipse"
TCK_URL="${TCK_WEBSOCKET_URL:-https://download.eclipse.org/jakartaee/websocket/2.2/jakarta-websocket-tck-${BUNDLE_VER}.zip}"
# https://download.eclipse.org/jakartaee/websocket/2.2/jakarta-websocket-tck-2.2.0.zip.sha256, and sha256sum of the zip.
TCK_SHA256="${TCK_WEBSOCKET_SHA256:-ff50825305bd1318a4e6bdfab21b829cfd8cf89fab8a970f007b52636d3f2629}"
MODE="${1:-install}"

LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$PWD/.tck-repository}"
JARS=(websocket-tck-common websocket-tck-spec-tests)

installed() {
    local jar
    for jar in "${JARS[@]}"; do
        [ -f "$LOCAL_REPOSITORY/jakarta/tck/$jar/$LOCAL_VER/$jar-$LOCAL_VER.jar" ] || return 1
    done
    return 0
}

case "$MODE" in
    --verify)
        if installed; then echo "Jakarta WebSocket TCK $BUNDLE_VER: installed"; exit 0; fi
        echo "Jakarta WebSocket TCK $BUNDLE_VER: missing from $LOCAL_REPOSITORY (run $0)" >&2; exit 1 ;;
    --force) ;;
    install)
        if installed; then echo "Jakarta WebSocket TCK $BUNDLE_VER already installed"; exit 0; fi ;;
    *) echo "Usage: $0 [--force|--verify]" >&2; exit 64 ;;
esac

sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo ">>> Downloading $TCK_URL"
curl -fsSL --retry 3 --retry-delay 2 -o "$TMP/websocket-tck.zip" "$TCK_URL"
actual="$(sha256 "$TMP/websocket-tck.zip")"
if [ "$actual" != "$TCK_SHA256" ]; then
    echo "SHA-256 mismatch for $TCK_URL: expected $TCK_SHA256, got $actual" >&2
    exit 1
fi
echo ">>> SHA-256 verified ($actual)"
unzip -q "$TMP/websocket-tck.zip" -d "$TMP"

echo ">>> Installing the TCK jars into $LOCAL_REPOSITORY"
for jar in "${JARS[@]}"; do
    # A generated POM: those of the bundle name a parent, and no dependency.
    cp "$TMP/websocket-tck/artifacts/$jar-$BUNDLE_VER.jar" "$TMP/$jar.jar"
    ./mvnw -q -B -ntp "-Dmaven.repo.local=$LOCAL_REPOSITORY" "-Dmaven.repo.local.tail=$HOME/.m2/repository" \
        org.apache.maven.plugins:maven-install-plugin:3.1.3:install-file "-Dfile=$TMP/$jar.jar" \
        -DgroupId=jakarta.tck "-DartifactId=$jar" "-Dversion=$LOCAL_VER" -Dpackaging=jar -DgeneratePom=true
done
echo ">>> Jakarta WebSocket TCK $BUNDLE_VER installed into $LOCAL_REPOSITORY"
