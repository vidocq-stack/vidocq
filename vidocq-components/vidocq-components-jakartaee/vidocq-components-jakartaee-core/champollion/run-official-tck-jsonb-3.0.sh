#!/usr/bin/env bash
# run-official-tck-jsonb-3.0.sh — runs the official Jakarta JSON-B 3.0 TCK
#
# Usage:
#   ./run-official-tck-jsonb-3.0.sh                    # full suite (default, same as `all`)
#   ./run-official-tck-jsonb-3.0.sh all                # full suite
#   ./run-official-tck-jsonb-3.0.sh all --static       # static codegen mode
#   ./run-official-tck-jsonb-3.0.sh -Dtest=Foo         # targeted test
#
# The official jakarta.json.bind:jakarta-json-bind-tck TCK must be
# installed in the local Maven repository the script reads (./install-tck.sh, see TCK.md).

set -euo pipefail
cd "$(dirname "$0")"

# `all` is the default: the `smoke` mode below names BasicSmokeTest, which exists
# nowhere in this repository, so the default run failed — silently, until the exit
# code was fixed. Keep the mode for the day a smoke test exists again.
MODE="${1:-all}"
shift || true
STATIC="${1:-}"
TCK_DIR="champollion-tck"
LOG="$TCK_DIR/target/tck-jsonb-output.log"
REPORT="$TCK_DIR/target/tck-report-jsonb.txt"

# Every Maven call reads and writes a local repository private to this checkout, above the shared
# ~/.m2/repository it only reads: an install from a branch never shadows the published snapshot every
# other build of the machine resolves (BUG-20261123-57). TCK_LOCAL_REPOSITORY moves it. install-tck.sh
# installs the TCK jars there too; an older install left them in ~/.m2/repository, found through the tail.
LOCAL_REPOSITORY="${TCK_LOCAL_REPOSITORY:-$PWD/.tck-repository}"
REPOSITORY_ARGS=("-Dmaven.repo.local=$LOCAL_REPOSITORY" "-Dmaven.repo.local.tail=$HOME/.m2/repository")

# Check that the TCK is in one of the two repositories
TCK_JAR="jakarta/json/bind/jakarta.json.bind-tck/3.0.0/jakarta.json.bind-tck-3.0.0.jar"
if [ ! -f "$LOCAL_REPOSITORY/$TCK_JAR" ] && [ ! -f "$HOME/.m2/repository/$TCK_JAR" ]; then
    echo ""
    echo "═══════════════════════════════════════════════════════════════════"
    echo "  Jakarta JSON-B 3.0 TCK not found in the local Maven repository."
    echo "  Expected: $LOCAL_REPOSITORY/$TCK_JAR"
    echo "        or: $HOME/.m2/repository/$TCK_JAR"
    echo ""
    echo "  Run ./install-tck.sh to download and install it."
    echo "  See also TCK.md."
    echo "═══════════════════════════════════════════════════════════════════"
    echo ""
    exit 78  # EX_CONFIG (skip)
fi

echo ">>> 1. Build Champollion reactor (skip tests) into $LOCAL_REPOSITORY"
./mvnw -ntp "${REPOSITORY_ARGS[@]}" install -DskipTests >/dev/null 2>&1 || mvn -ntp "${REPOSITORY_ARGS[@]}" install -DskipTests >/dev/null

# Static mode: recompile the TCK fixtures with champollion-codegen-apt
if [ "$STATIC" = "--static" ]; then
    echo ">>> 1b. --static mode: preparing the AOT bindings"
    echo "    (M5.13: TCK extraction + recompilation with JsonbStaticProcessor)"
    echo "    Implementation deferred — see TCK.md."
fi

echo ">>> 2. Run TCK JSON-B 3.0 ($MODE)"
mkdir -p "$TCK_DIR/target"

# champollion-tck is in the reactor, enabled by the `tck` Maven profile
# (TCK harmonisation, same pattern as the vidocq-runtime-tck-* runners).
# Exit code of the TCK itself. `set -o pipefail` above makes each pipeline below carry
# mvn's status rather than tee's, and the trailing `||` keeps `set -e` from aborting so the
# report is still produced on a red suite. It used to be `|| true`, which also threw the
# status away: the script exited 0 whatever happened, and a run that cannot fail certifies
# nothing (Vidocq/GestionProjet#9).
tck_rc=0

case "$MODE" in
    smoke)
        mvn -B -ntp "${REPOSITORY_ARGS[@]}" -P"tck,jsonb-tck" -pl champollion-tck test -Dtest=BasicSmokeTest 2>&1 | tee "$LOG" || tck_rc=1
        ;;
    all)
        mvn -B -ntp "${REPOSITORY_ARGS[@]}" -P"tck,jsonb-tck" -pl champollion-tck test 2>&1 | tee "$LOG" || tck_rc=1
        ;;
    *)
        mvn -B -ntp "${REPOSITORY_ARGS[@]}" -P"tck,jsonb-tck" -pl champollion-tck test "$MODE" "$@" 2>&1 | tee "$LOG" || tck_rc=1
        ;;
esac

echo ""
echo ">>> 3. Writing the report ($REPORT)"
{
    echo "Champollion JSON-B 3.0 TCK Report"
    echo "Generated : $(date -u +'%Y-%m-%dT%H:%M:%SZ')"
    echo "Mode      : $MODE${STATIC:+ ($STATIC)}"
    echo ""
    grep -E "Tests run:|FAIL|PASS|ERROR" "$LOG" | tail -50 || echo "(no surefire summary)"
} > "$REPORT"

echo ""
cat "$REPORT"

# The report is printed; now tell the caller the truth.
if [ "$tck_rc" -ne 0 ]; then
    echo ""
    echo "!!! TCK FAILED — see $LOG"
fi
exit "$tck_rc"
