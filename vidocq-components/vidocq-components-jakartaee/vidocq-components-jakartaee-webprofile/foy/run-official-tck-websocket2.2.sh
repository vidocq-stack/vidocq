#!/bin/bash
set -e

# ==============================================================================
# Launcher for the official Jakarta WebSocket 2.2 TCK against Foy
# ==============================================================================

SMOKE_TEST="com.sun.ts.tests.websocket.api.jakarta.websocket.closereason.WSClientIT"

usage() {
    cat <<'EOF'
Usage: run-official-tck-websocket2.2.sh [options] [maven-args...]

Runs the official Jakarta WebSocket 2.2 TCK (foy-websocket-tck) against Foy, once
install-tck-websocket.sh has installed its jars. With no selection option, a single class
is run.

Options:
  --all                    Run the WHOLE suite.
  --no-install             Skip the reactor install step (code unchanged since the last build);
                           the test container of foy-tck is still installed.
  --dry-run                Print the Maven commands without running them.
  -h, --help               Show this help.
  -Dtest=<pattern>         Forwarded to surefire (class, class#method, ...).
  Any other -D... argument is forwarded to Maven.

Environment:
  TCK_LOCAL_REPOSITORY     The local repository every Maven call reads and writes, above the
                           shared ~/.m2/repository it only reads (default: .tck-repository here).
EOF
}

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

MVN_ARGS=()
DO_INSTALL=true
DRY_RUN=false
SELECTED=false

while [ $# -gt 0 ]; do
    case "$1" in
        -h|--help) usage; exit 0 ;;
        --all) SELECTED=true ;;
        --no-install) DO_INSTALL=false ;;
        --dry-run) DRY_RUN=true ;;
        -Dtest=*) SELECTED=true; MVN_ARGS+=("$1") ;;
        -D*) MVN_ARGS+=("$1") ;;
        *) echo "error: unknown argument '$1'" >&2; usage >&2; exit 2 ;;
    esac
    shift
done

if [ "$SELECTED" = false ]; then
    MVN_ARGS+=("-Dtest=$SMOKE_TEST")
    echo "No test specified: running $SMOKE_TEST. The whole suite: --all"
fi

run() {
    if [ "$DRY_RUN" = true ]; then
        echo "[dry-run] $*"
    else
        "$@"
    fi
}

# A local repository private to this checkout, as run-official-tck-servlet6.1.sh does (BUG-20261123-57).
LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$SCRIPT_DIR/.tck-repository}"
MAVEN=(./mvnw -ntp "-Dmaven.repo.local=$LOCAL_REPOSITORY" "-Dmaven.repo.local.tail=$HOME/.m2/repository")

if [ "$DRY_RUN" = false ]; then
    ./install-tck-websocket.sh --verify
fi

if [ "$DO_INSTALL" = true ]; then
    echo "[1/3] Installing the Foy reactor into $LOCAL_REPOSITORY"
    run "${MAVEN[@]}" install -DskipTests
fi

# Also with --no-install: a build without the tck profile leaves foy-tck out.
echo "[2/3] Installing the Arquillian container of foy-tck"
run "${MAVEN[@]}" -Ptck -pl foy-tck install -DskipTests

echo "[3/3] Running the TCK"
run "${MAVEN[@]}" -Ptck,tck-official -pl foy-websocket-tck test "${MVN_ARGS[@]}"
