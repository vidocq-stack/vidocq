#!/usr/bin/env bash
# install-tck.sh — downloads the official Jakarta EE Core Profile 11 TCK from the Eclipse Foundation and installs the
# two artifacts this runner needs into a local Maven repository:
#   jakarta.tck.coreprofile:core-tck-parent:11.0.1 (pom), jakarta.tck.coreprofile:core-profile-tck-impl:11.0.1.
#
# 11.0.1 is not on Maven Central (only 11.0.0 is, and 11.0.0 fails three tests on JDK 24+ in its own helper,
# ee.jakarta.tck.core.common.Utils: jakartaee/platform-tck#2730). The bundle is checked against the SHA-256 Eclipse
# publishes next to it. core-profile-tck-impl is installed with the pom its jar carries
# (META-INF/maven/.../pom.xml), the same pom Maven Central publishes for 11.0.0, so its dependencies resolve as they
# did; the bundle's own artifacts/pom.xml installs it with a generated pom that has none.
#
# Usage:
#   ./install-tck.sh            install if missing (idempotent)
#   ./install-tck.sh --force    download and install again
#   ./install-tck.sh --verify   only check that the artifacts are in place (exit 1 otherwise)
#
# Environment:
#   TCK_LOCAL_REPOSITORY   The local repository the artifacts are installed into (default: ~/.m2/repository). A
#                          branch build installs into a scratch repository instead: point this at the one given to
#                          -Dmaven.repo.local. ~/.m2/repository is then only read. The TCK nightly points it at the
#                          runner's ~/.m2/repository before the install of the runtime.
#   TCK_URL                URL of the bundle (a file:// URL works for an offline copy)
#   TCK_SHA256             SHA-256 of the bundle (default: the one Eclipse publishes for 11.0.1)

set -euo pipefail
cd "$(dirname "$0")"

TCK_VER=11.0.1
TCK_URL="${TCK_URL:-https://download.eclipse.org/jakartaee/coreprofile/11.0/jakarta-core-profile-tck-${TCK_VER}.zip}"
# https://download.eclipse.org/jakartaee/coreprofile/11.0/jakarta-core-profile-tck-11.0.1.zip.sha256, and sha256sum
# of the zip.
TCK_SHA256="${TCK_SHA256:-60ad372bf6d808ff09cf727387d6f1917e6265303849da72b9d275c95a9d24f3}"
MODE="${1:-install}"

SHARED_REPOSITORY="$HOME/.m2/repository"
LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$SHARED_REPOSITORY}"
REPOSITORY_ARGS=("-Dmaven.repo.local=$LOCAL_REPOSITORY")
if [ "$LOCAL_REPOSITORY" != "$SHARED_REPOSITORY" ]; then
    REPOSITORY_ARGS+=("-Dmaven.repo.local.tail=$SHARED_REPOSITORY")
fi
MVNW="$(cd ../../.. && pwd)/mvnw"
ARTIFACTS=(
    "jakarta/tck/coreprofile/core-tck-parent/$TCK_VER/core-tck-parent-$TCK_VER.pom"
    "jakarta/tck/coreprofile/core-profile-tck-impl/$TCK_VER/core-profile-tck-impl-$TCK_VER.jar"
    "jakarta/tck/coreprofile/core-profile-tck-impl/$TCK_VER/core-profile-tck-impl-$TCK_VER.pom"
)

installed_in() { # repository: the artifacts are there
    local artifact
    for artifact in "${ARTIFACTS[@]}"; do
        [ -f "$1/$artifact" ] || return 1
    done
    return 0
}

installed() { installed_in "$LOCAL_REPOSITORY" || installed_in "$SHARED_REPOSITORY"; }

case "$MODE" in
    --verify)
        if installed; then echo "Jakarta EE Core Profile TCK $TCK_VER: installed"; exit 0; fi
        echo "Jakarta EE Core Profile TCK $TCK_VER: missing from $LOCAL_REPOSITORY (run ./install-tck.sh)" >&2; exit 1 ;;
    --force) ;;
    install)
        if installed; then echo "Jakarta EE Core Profile TCK $TCK_VER already installed"; exit 0; fi ;;
    -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
    *) echo "Usage: $0 [--force|--verify]" >&2; exit 64 ;;
esac

sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo ">>> Downloading $TCK_URL"
curl -fsSL --retry 3 --retry-delay 2 -o "$TMP/core-profile-tck.zip" "$TCK_URL"
actual="$(sha256 "$TMP/core-profile-tck.zip")"
if [ "$actual" != "$TCK_SHA256" ]; then
    echo "SHA-256 mismatch for $TCK_URL: expected $TCK_SHA256, got $actual" >&2
    exit 1
fi
echo ">>> SHA-256 verified ($actual)"
unzip -q "$TMP/core-profile-tck.zip" -d "$TMP"
A="$TMP/core-profile-tck-$TCK_VER/artifacts"
unzip -q -p "$A/core-profile-tck-impl-$TCK_VER.jar" \
    "META-INF/maven/jakarta.tck.coreprofile/core-profile-tck-impl/pom.xml" > "$TMP/core-profile-tck-impl.pom"

install_file() { # file pom
    "$MVNW" -q -B -ntp -Dgib.disable=true "${REPOSITORY_ARGS[@]}" org.apache.maven.plugins:maven-install-plugin:3.1.3:install-file \
        "-Dfile=$1" "-DpomFile=$2"
    return 0
}

echo ">>> Installing the TCK artifacts into $LOCAL_REPOSITORY"
install_file "$A/core-tck-parent-$TCK_VER.pom" "$A/core-tck-parent-$TCK_VER.pom"
install_file "$A/core-profile-tck-impl-$TCK_VER.jar" "$TMP/core-profile-tck-impl.pom"
echo ">>> Jakarta EE Core Profile TCK $TCK_VER installed into $LOCAL_REPOSITORY"
