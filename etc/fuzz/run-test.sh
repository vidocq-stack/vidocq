#!/usr/bin/env bash
# Tests of etc/fuzz/run.sh, with a stub in place of Maven: what is public must name targets and nothing else.
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# The findings a failing run plants, one per module, as Jazzer writes them into the module it fuzzes.
planted=planted-by-run-test
left() { find . -name "$planted" -not -path '*/target/*'; }

fail() { echo "FAIL: $*" >&2; left | xargs rm -f; exit 1; }

cat > "$tmp/failing" <<'STUB'
#!/usr/bin/env bash
case "$*" in *test-compile*) exit 0 ;; esac
echo SECRET-INPUT
while [ "$1" != -pl ]; do shift; done
mkdir -p "$2/src/test/resources"
echo SECRET-INPUT > "$2/src/test/resources/planted-by-run-test"
exit 1
STUB
cat > "$tmp/passing" <<'STUB'
#!/usr/bin/env bash
echo "Done 1 runs in 0 second(s)"
STUB
cat > "$tmp/matching-nothing" <<'STUB'
#!/usr/bin/env bash
echo "BUILD SUCCESS"
STUB
chmod +x "$tmp"/failing "$tmp"/passing "$tmp"/matching-nothing
targets=$(find . -name targets.txt -path '*-fuzz/*' -not -path '*/target/*' -exec cat {} + | grep -c '#')
modules=$(find . -name targets.txt -path '*-fuzz/*' -not -path '*/target/*' | wc -l)

# A private directory nobody prepared is a volume that is not mounted: the findings would vanish with the job.
mkdir "$tmp/unmounted"
if FUZZ_MAVEN="$tmp/passing" etc/fuzz/run.sh 80 "$tmp/unmounted" > "$tmp/out" 2>&1; then fail "a directory without its marker must be refused"; fi
if grep -q ' PASS ' "$tmp/out"; then fail "targets ran without a place to keep findings"; fi
for d in private private2 private3; do mkdir "$tmp/$d" && touch "$tmp/$d/.fuzz-findings"; done

if FUZZ_MAVEN="$tmp/failing" etc/fuzz/run.sh 80 "$tmp/private" > "$tmp/out" 2>&1; then fail "a failing target must fail the run"; fi
[ "$(grep -c ' FAIL ' "$tmp/out")" -eq "$targets" ] || fail "one FAIL line per target expected"
if grep -q SECRET-INPUT "$tmp/out"; then fail "the input reached the public output"; fi
grep -rq SECRET-INPUT "$tmp/private" || fail "the private logs hold nothing"
[ -z "$(left)" ] || fail "a finding stayed in the checkout: $(left)"
[ "$(find "$tmp/private" -name "$planted" | wc -l)" -eq "$modules" ] || fail "a finding per module expected in the private directory"

FUZZ_MAVEN="$tmp/passing" etc/fuzz/run.sh 80 "$tmp/private2" > "$tmp/out" 2>&1 || fail "passing targets must pass: $(cat "$tmp/out")"
[ "$(grep -c ' PASS ' "$tmp/out")" -eq "$targets" ] || fail "one PASS line per target expected"

if FUZZ_MAVEN="$tmp/matching-nothing" etc/fuzz/run.sh 80 "$tmp/private3" > "$tmp/out" 2>&1; then fail "a target that fuzzed nothing must fail"; fi
echo OK
