#!/usr/bin/env bash
# Fuzzes every target of every *-fuzz module, one JVM per target, sharing a time budget between them (Vidocq/vidocq#271).
#
# Usage: etc/fuzz/run.sh <total-seconds> <private-dir>
#
# The CI log of this repository is public and a crashing input is not to be read there before its fix: this script
# prints the module, the target, its result and its duration, and nothing else of a run. Maven's output, the inputs and
# reproducers Jazzer writes, and the corpus kept from one night to the next all go under <private-dir>.
# FUZZ_ONLY names one module, such as chappe-fuzz, and gives it the whole budget.
# FUZZ_MAVEN replaces ./mvnw with its options (run-test.sh uses it).
set -euo pipefail

[ $# -eq 2 ] || { echo "usage: $0 <total-seconds> <private-dir>" >&2; exit 2; }
total=$1
cd "$(dirname "$0")/../.."
# The marker proves the directory is the prepared one, not an empty path of a container without its volume.
[ -f "$2/.fuzz-findings" ] || { echo "$2/.fuzz-findings is missing: is the volume mounted?" >&2; exit 2; }
mkdir -p "$2/corpus"
private=$(cd "$2" && pwd)
logs="$private/$(date -u +%Y-%m-%d)"
mkdir -p "$logs"
read -r -a maven <<< "${FUZZ_MAVEN:-./mvnw}"
options=(-ntp -B -Dgib.disable=true -Dsurefire.failIfNoSpecifiedTests=false)

lists=()
while IFS= read -r list; do lists+=("$list"); done \
    < <(find . -name targets.txt -path "*/${FUZZ_ONLY:-*-fuzz}/*" -not -path '*/target/*' | sed 's#^\./##' | sort)
[ ${#lists[@]} -gt 0 ] || { echo "no ${FUZZ_ONLY:-*-fuzz}/targets.txt found" >&2; exit 2; }
count=$(cat "${lists[@]}" | grep -c '#')
seconds=$((total / count))

# The files of a module that are not build output. In the C locale, like comm below: in another one, comm may refuse the
# order sort gave.
sources() {
    find "$1" -type f -not -path "$1/target/*" -not -path "$1/.cifuzz-corpus/*" | LC_ALL=C sort
}

failed=0
for list in "${lists[@]}"; do
    module=$(dirname "$list")
    name=$(basename "$module")
    # Compiled once, in the open: nothing here depends on an input. Packaged, here and for each target: a module of the
    # reactor that shades or copies another one's jar (humboldt-otel-api, vauban-core) cannot work on a classes
    # directory.
    "${maven[@]}" "${options[@]}" -q -pl "$module" -am package -DskipTests
    mkdir -p "$private/corpus/$name"
    [ -e "$module/.cifuzz-corpus" ] || ln -s "$private/corpus/$name" "$module/.cifuzz-corpus"
    while IFS= read -r target; do
        [ -n "$target" ] || continue
        log="$logs/$name-${target/\#/-}.log"
        before=$(sources "$module")
        start=$SECONDS
        result=PASS
        JAZZER_FUZZ=1 "${maven[@]}" "${options[@]}" -pl "$module" -am package \
            -Dtest="$target" -Djazzer.max_duration="${seconds}s" < /dev/null > "$log" 2>&1 || result=FAIL
        # A name that matches no test is a successful build that fuzzed nothing.
        grep -q '^Done [0-9]' "$log" || result=FAIL
        LC_ALL=C comm -13 <(printf '%s\n' "$before") <(sources "$module") | while IFS= read -r finding; do
            mkdir -p "$logs/findings/$(dirname "$finding")"
            mv "$finding" "$logs/findings/$finding"
        done
        echo "$name $target $result $((SECONDS - start))s"
        [ "$result" = PASS ] || failed=1
    done < "$list"
    [ ! -L "$module/.cifuzz-corpus" ] || rm "$module/.cifuzz-corpus"
done
exit "$failed"
