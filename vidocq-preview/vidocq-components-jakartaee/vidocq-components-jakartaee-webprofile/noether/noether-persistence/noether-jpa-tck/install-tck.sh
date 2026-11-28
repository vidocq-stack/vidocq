#!/usr/bin/env bash
# Installs the official Jakarta Persistence TCK into the local Maven repository the runner reads and unpacks the
# bundle (the SQL scripts the runner applies live only there, not in the Maven artifacts).
#
# The TCK is not on Maven Central. The bundle is downloaded from eclipse.org, its SHA-256 is checked against the one
# Eclipse publishes next to it, then its three jars (with their POMs and sources) and the parent POM are installed.
#
# Usage:
#   ./install-tck.sh            install if missing (idempotent)
#   ./install-tck.sh --force    download and install again
#   ./install-tck.sh --verify   only check that everything is in place (exit 1 otherwise)
#
# Environment:
#   TCK_LOCAL_REPOSITORY   The local repository the artifacts are installed into (default: .tck-repository in the
#                          Noether folder, the one run-official-tck-persistence-3.2.sh reads), above ~/.m2/repository,
#                          which is only read (BUG-20261123-57). A TCK an older install left in ~/.m2/repository
#                          counts as installed.
#   TCK_VER                version (default 3.2.1)
#   TCK_URL                URL of the bundle (a file:// URL works for an offline copy of the bundle)
#   TCK_SHA256             SHA-256 of the bundle. Default: the one Eclipse publishes next to the 3.2.1 bundle; for
#                          another version, the .sha256 file next to an http(s) TCK_URL.

set -euo pipefail
cd "$(dirname "$0")"

DEFAULT_VER=3.2.1
TCK_VER="${TCK_VER:-$DEFAULT_VER}"
TCK_URL="${TCK_URL:-https://download.eclipse.org/jakartaee/persistence/3.2/jakarta-persistence-tck-${TCK_VER}.zip}"
CACHE="../.tck-cache"
BUNDLE_DIR="$CACHE/persistence-tck-$TCK_VER"
if [ -z "${TCK_SHA256:-}" ] && [ "$TCK_VER" = "$DEFAULT_VER" ]; then
    TCK_SHA256=1d282675f43fa13cf8ab2537d6dbfb1e1c95f7b838ab7cdd053e185c363a6519
fi
LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$(cd ../.. && pwd)/.tck-repository}"
SHARED_REPOSITORY="$HOME/.m2/repository"
REPOSITORY_ARGS=("-Dmaven.repo.local=$LOCAL_REPOSITORY" "-Dmaven.repo.local.tail=$SHARED_REPOSITORY")
MVNW="../../mvnw"
MODE="${1:-install}"

installed_in() { # repository: the four artifacts are there
    local tck="$1/jakarta/tck"
    [ -f "$tck/persistence-tck-spec-tests/$TCK_VER/persistence-tck-spec-tests-$TCK_VER.jar" ] \
        && [ -f "$tck/persistence-tck-common/$TCK_VER/persistence-tck-common-$TCK_VER.jar" ] \
        && [ -f "$tck/dbprocedures/$TCK_VER/dbprocedures-$TCK_VER.jar" ] \
        && [ -f "$tck/persistence-tck/$TCK_VER/persistence-tck-$TCK_VER.pom" ]
}

installed() {
    { installed_in "$LOCAL_REPOSITORY" || installed_in "$SHARED_REPOSITORY"; } \
        && [ -f "$BUNDLE_DIR/sql/postgresql/postgresql.ddl.persistence.sql" ]
}

case "$MODE" in
    --verify)
        if installed; then echo "Jakarta Persistence TCK $TCK_VER: installed"; exit 0; fi
        echo "Jakarta Persistence TCK $TCK_VER: missing (run ./install-tck.sh)" >&2; exit 1 ;;
    --force) ;;
    install)
        if installed; then echo "Jakarta Persistence TCK $TCK_VER already installed"; exit 0; fi ;;
    *) echo "Usage: $0 [--force|--verify]" >&2; exit 64 ;;
esac

sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

mkdir -p "$CACHE"
ZIP="$CACHE/jakarta-persistence-tck-$TCK_VER.zip"
echo ">>> Downloading $TCK_URL"
curl -fsSL -o "$ZIP" "$TCK_URL"
if [ -z "${TCK_SHA256:-}" ] && [[ "$TCK_URL" == http* ]]; then
    TCK_SHA256="$(curl -fsSL "$TCK_URL.sha256" | tr -d '[:space:]' | cut -c1-64)"
fi
if [ -n "${TCK_SHA256:-}" ]; then
    actual="$(sha256 "$ZIP")"
    if [ "$TCK_SHA256" != "$actual" ]; then
        echo "SHA-256 mismatch for $ZIP: expected $TCK_SHA256, got $actual" >&2
        exit 1
    fi
    echo ">>> SHA-256 verified ($actual)"
else
    echo ">>> No SHA-256 to check the bundle against (TCK_SHA256 unset, TCK_URL not http)"
fi

rm -rf "$BUNDLE_DIR" "$CACHE/persistence-tck"
unzip -q "$ZIP" -d "$CACHE"
mv "$CACHE/persistence-tck" "$BUNDLE_DIR"
A="$BUNDLE_DIR/artifacts"

install_file() { # file pomFile [sources]
    local extra=()
    [ -n "${3:-}" ] && extra=("-Dsources=$3")
    "$MVNW" -q -B -ntp "${REPOSITORY_ARGS[@]}" org.apache.maven.plugins:maven-install-plugin:3.1.3:install-file \
        "-Dfile=$1" "-DpomFile=$2" "${extra[@]}"
}

echo ">>> Installing the TCK artifacts into $LOCAL_REPOSITORY"
install_file "$A/persistence-tck-$TCK_VER.pom" "$A/persistence-tck-$TCK_VER.pom"
for artifact in persistence-tck-common persistence-tck-spec-tests dbprocedures; do
    install_file "$A/$artifact-$TCK_VER.jar" "$A/$artifact-$TCK_VER.pom" "$A/$artifact-$TCK_VER-sources.jar"
done
installed && echo ">>> Jakarta Persistence TCK $TCK_VER installed (bundle unpacked in $BUNDLE_DIR)"
