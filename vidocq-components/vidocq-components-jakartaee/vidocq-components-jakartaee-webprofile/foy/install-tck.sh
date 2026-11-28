#!/usr/bin/env bash
# install-tck.sh — downloads the official Jakarta Servlet 6.1 TCK from the Eclipse Foundation and installs its three
# artifacts into the local Maven repository run-official-tck-servlet6.1.sh reads:
#   jakarta.tck:servlet-tck:6.1.0 (pom), jakarta.tck:servlet-tck-runtime:6.1.0, jakarta.tck:servlet-tck-util:6.1.0.
#
# The TCK is not on Maven Central. The bundle is checked against the SHA-256 Eclipse publishes next to it, then the
# artifacts are installed as the bundle's own artifacts/artifact-install.sh installs them (explicit coordinates,
# generated POMs), the way foy-tck/tck-baseline.txt was measured.
#
# Usage:
#   ./install-tck.sh            install if missing (idempotent)
#   ./install-tck.sh --force    download and install again
#   ./install-tck.sh --verify   only check that the artifacts are in place (exit 1 otherwise)
#
# Environment:
#   TCK_LOCAL_REPOSITORY   The local repository the artifacts are installed into (default: .tck-repository in this
#                          folder, the one run-official-tck-servlet6.1.sh reads), above ~/.m2/repository, which is
#                          only read (BUG-20261123-57). Artifacts installed by hand in ~/.m2/repository count as
#                          installed. The TCK nightly points it at the runner's ~/.m2/repository for the runtime's
#                          Servlet TCK runner (vidocq-runtime-tck-foy-servlet), which the install step builds.
#   TCK_URL                URL of the bundle (a file:// URL works for an offline copy)
#   TCK_SHA256             SHA-256 of the bundle (default: the one Eclipse publishes for 6.1.0)

set -euo pipefail
cd "$(dirname "$0")"

TCK_VER=6.1.0
TCK_URL="${TCK_URL:-https://download.eclipse.org/jakartaee/servlet/6.1/jakarta-servlet-tck-${TCK_VER}.zip}"
# https://download.eclipse.org/jakartaee/servlet/6.1/jakarta-servlet-tck-6.1.0.zip.sha256, and sha256sum of the zip.
TCK_SHA256="${TCK_SHA256:-1170697a87622a920bd50f0a68ed594c6efc5e17dd370566312194c4e12bec29}"
MODE="${1:-install}"

LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$PWD/.tck-repository}"
SHARED_REPOSITORY="$HOME/.m2/repository"
REPOSITORY_ARGS=("-Dmaven.repo.local=$LOCAL_REPOSITORY" "-Dmaven.repo.local.tail=$SHARED_REPOSITORY")
ARTIFACTS=(
    "jakarta/tck/servlet-tck/$TCK_VER/servlet-tck-$TCK_VER.pom"
    "jakarta/tck/servlet-tck-runtime/$TCK_VER/servlet-tck-runtime-$TCK_VER.jar"
    "jakarta/tck/servlet-tck-util/$TCK_VER/servlet-tck-util-$TCK_VER.jar"
)

installed_in() { # repository: the three artifacts are there
    local artifact
    for artifact in "${ARTIFACTS[@]}"; do
        [ -f "$1/$artifact" ] || return 1
    done
    return 0
}

installed() { installed_in "$LOCAL_REPOSITORY" || installed_in "$SHARED_REPOSITORY"; }

case "$MODE" in
    --verify)
        if installed; then echo "Jakarta Servlet TCK $TCK_VER: installed"; exit 0; fi
        echo "Jakarta Servlet TCK $TCK_VER: missing from $LOCAL_REPOSITORY (run ./install-tck.sh)" >&2; exit 1 ;;
    --force) ;;
    install)
        if installed; then echo "Jakarta Servlet TCK $TCK_VER already installed"; exit 0; fi ;;
    -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
    *) echo "Usage: $0 [--force|--verify]" >&2; exit 64 ;;
esac

sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo ">>> Downloading $TCK_URL"
curl -fsSL --retry 3 --retry-delay 2 -o "$TMP/servlet-tck.zip" "$TCK_URL"
actual="$(sha256 "$TMP/servlet-tck.zip")"
if [ "$actual" != "$TCK_SHA256" ]; then
    echo "SHA-256 mismatch for $TCK_URL: expected $TCK_SHA256, got $actual" >&2
    exit 1
fi
echo ">>> SHA-256 verified ($actual)"
unzip -q "$TMP/servlet-tck.zip" -d "$TMP"
A="$TMP/servlet-tck/artifacts"

install_file() { # file artifactId packaging
    ./mvnw -q -B -ntp "${REPOSITORY_ARGS[@]}" org.apache.maven.plugins:maven-install-plugin:3.1.3:install-file \
        "-Dfile=$1" -DgroupId=jakarta.tck "-DartifactId=$2" "-Dversion=$TCK_VER" "-Dpackaging=$3"
    return 0
}

echo ">>> Installing the TCK artifacts into $LOCAL_REPOSITORY"
install_file "$A/servlet-tck-$TCK_VER.pom" servlet-tck pom
install_file "$A/servlet-tck-runtime-$TCK_VER.jar" servlet-tck-runtime jar
install_file "$A/servlet-tck-util-$TCK_VER.jar" servlet-tck-util jar
echo ">>> Jakarta Servlet TCK $TCK_VER installed into $LOCAL_REPOSITORY"
