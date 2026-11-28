#!/usr/bin/env bash
# install-tck.sh — downloads the official Jakarta JSON-P 2.1 and JSON-B 3.0 TCKs from the Eclipse Foundation and
# installs them into the local Maven repository the run scripts read.
#
# Usage: ./install-tck.sh [--force] [jsonp|jsonb|all]    # default: all
#
# Idempotent: nothing is downloaded when the TCK jar is already in that repository, or in ~/.m2/repository (where
# this script installed it before). --force downloads and installs again.
#
# Environment:
#   TCK_LOCAL_REPOSITORY   The local repository the artifacts are installed into (default: .tck-repository in this
#                          folder, the one run-official-tck-jsonp-2.1.sh and run-official-tck-jsonb-3.0.sh read),
#                          above ~/.m2/repository, which is only read (BUG-20261123-57).
#   JSONP_URL, JSONP_SHA256, JSONB_URL, JSONB_SHA256
#                          Another copy of a bundle (a file:// URL works for an offline mirror) and its SHA-256.
#                          The defaults are the Eclipse bundles and the SHA-256 Eclipse publishes next to them.

set -euo pipefail
cd "$(dirname "$0")"

FORCE=0
if [ "${1:-}" = "--force" ]; then FORCE=1; shift; fi
WHAT="${1:-all}"

JSONP_URL="${JSONP_URL:-https://download.eclipse.org/jakartaee/jsonp/2.1/jakarta-jsonp-tck-2.1.1.zip}"
JSONP_SHA256="${JSONP_SHA256:-949f203de84deffa8c7892b555918e42f1dd220ccb7b6800741ea58af62737c1}"
JSONB_URL="${JSONB_URL:-https://download.eclipse.org/jakartaee/jsonb/3.0/jakarta-jsonb-tck-3.0.0.zip}"
JSONB_SHA256="${JSONB_SHA256:-954fd9a3a67059ddeabe5f51462a6a3b542c94fc798094dd8c312a6a28ef2d0b}"

LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$PWD/.tck-repository}"
SHARED_REPOSITORY="$HOME/.m2/repository"
REPOSITORY_ARGS=("-Dmaven.repo.local=$LOCAL_REPOSITORY" "-Dmaven.repo.local.tail=$SHARED_REPOSITORY")
JSONP_JAR="jakarta/json/jakarta.json-tck-tests/2.1.1/jakarta.json-tck-tests-2.1.1.jar"
JSONB_JAR="jakarta/json/bind/jakarta.json.bind-tck/3.0.0/jakarta.json.bind-tck-3.0.0.jar"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# The repository holding the jar at that path: the local one, else the shared one; nothing when neither does.
installed_in() {
    if [ -f "$LOCAL_REPOSITORY/$1" ]; then
        echo "$LOCAL_REPOSITORY"
    elif [ -f "$SHARED_REPOSITORY/$1" ]; then
        echo "$SHARED_REPOSITORY"
    fi
    return 0
}

sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

download() { # url sha256 file
    echo "    download $1"
    curl -fsSL --retry 3 --retry-delay 2 -o "$3" "$1"
    local actual
    actual="$(sha256 "$3")"
    if [ "$actual" != "$2" ]; then
        echo "SHA-256 mismatch for $1: expected $2, got $actual" >&2
        exit 1
    fi
    echo "    SHA-256 verified ($actual)"
    return 0
}

install_file() { # file pomFile [packaging]
    echo "    install:install-file $(basename "$1")"
    local extra=()
    [ -n "${3:-}" ] && extra=("-Dpackaging=$3")
    mvn -q -B -ntp "${REPOSITORY_ARGS[@]}" install:install-file \
        -Dfile="$1" -DpomFile="$2" "${extra[@]}" -DcreateChecksum=true
    return 0
}

# True, with a message, when the jar at that path is installed and --force is not given.
skip() {
    local found
    found="$(installed_in "$1")"
    [ "$FORCE" = 0 ] && [ -n "$found" ] && echo "    already installed in $found. Skip."
}

install_jsonp() {
    echo ">>> JSON-P 2.1 TCK"
    if skip "$JSONP_JAR"; then return 0; fi
    download "$JSONP_URL" "$JSONP_SHA256" "$TMP/jsonp.zip"
    unzip -q "$TMP/jsonp.zip" -d "$TMP/jsonp"
    local a="$TMP/jsonp/jsonp-tck/artifacts"
    install_file "$a/jakarta.json-tck-common-2.1.1.jar" "$a/jakarta.json-tck-common-2.1.1.pom"
    install_file "$a/jakarta.json-tck-tests-2.1.1.jar" "$a/jakarta.json-tck-tests-2.1.1.pom"
    install_file "$a/jakarta.json-tck-tests-pluggability-2.1.1.jar" "$a/jakarta.json-tck-tests-pluggability-2.1.1.pom"
    # The aggregator (parent) POM
    install_file "$a/jakarta.json-tck-2.1.1.pom" "$a/jakarta.json-tck-2.1.1.pom" pom
    return 0
}

install_jsonb() {
    echo ">>> JSON-B 3.0 TCK"
    if skip "$JSONB_JAR"; then return 0; fi
    download "$JSONB_URL" "$JSONB_SHA256" "$TMP/jsonb.zip"
    unzip -q "$TMP/jsonb.zip" -d "$TMP/jsonb"
    local a="$TMP/jsonb/jsonb-tck/artifacts"
    install_file "$a/jakarta.json.bind-tck-3.0.0.jar" "$a/jakarta.json.bind-tck-3.0.0.pom"
    return 0
}

case "$WHAT" in
    jsonp) install_jsonp ;;
    jsonb) install_jsonb ;;
    all)   install_jsonp; install_jsonb ;;
    *)     echo "Usage: $0 [--force] [jsonp|jsonb|all]"; exit 64 ;;
esac

echo ""
echo "TCK installation done:"
for jar in "$JSONP_JAR" "$JSONB_JAR"; do
    found="$(installed_in "$jar")"
    if [ -n "$found" ]; then echo "    $found/$jar"; fi
done
exit 0
