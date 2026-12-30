#!/usr/bin/env bash
# Clones the monorepo, fuzzes it with etc/fuzz/run.sh, and keeps the findings and the corpus in private object storage:
# the disk of a task disappears with its virtual machine.
#
# FUZZ_REMOTE      where to keep them, as rclone names it (default: cellar:$FUZZ_BUCKET)
# FUZZ_SECONDS     the time shared between the targets (default: 600)
# FUZZ_ONLY        one module, such as chappe-fuzz (default: all of them)
# FUZZ_REF         the branch to fuzz (default: main)
# FUZZ_REPOSITORY  the repository to clone
#
# The log names targets and results, like the nightly job's. The findings are in the storage only. runs/<date>/summary.json
# holds what the log says, for a report: it can be published, run.tar.gz beside it cannot.
set -euo pipefail

remote=${FUZZ_REMOTE:-cellar:${FUZZ_BUCKET:?FUZZ_BUCKET or FUZZ_REMOTE is required}}
export RCLONE_CONFIG=/dev/null
if [ -n "${CELLAR_ADDON_HOST:-}" ]; then
    export RCLONE_CONFIG_CELLAR_TYPE=s3 RCLONE_CONFIG_CELLAR_PROVIDER=Other RCLONE_CONFIG_CELLAR_REGION=us-east-1
    export RCLONE_CONFIG_CELLAR_ENDPOINT="${CELLAR_ENDPOINT:-https://$CELLAR_ADDON_HOST}"
    export RCLONE_CONFIG_CELLAR_ACCESS_KEY_ID="$CELLAR_ADDON_KEY_ID"
    export RCLONE_CONFIG_CELLAR_SECRET_ACCESS_KEY="$CELLAR_ADDON_KEY_SECRET"
fi
run=$(date -u +%Y-%m-%dT%H%M%SZ)
private=$HOME/private
mkdir -p "$private/corpus"
touch "$private/.fuzz-findings"

# Before the hour of fuzzing, not after it: a storage that cannot be written loses the findings.
date -u | rclone rcat "$remote/runs/$run/started"

# What run.sh prints is one line per target: <module> <Class#method> <PASS|FAIL> <seconds>s.
summary() {
    printf '{"run":"%s","commit":"%s","budgetSeconds":%s,"exit":%s,"targets":[' \
        "$run" "${commit:-}" "${FUZZ_SECONDS:-600}" "$1"
    [ ! -f "$HOME/results" ] || awk '$3 == "PASS" || $3 == "FAIL" {
        printf "%s{\"module\":\"%s\",\"target\":\"%s\",\"result\":\"%s\",\"seconds\":%d}", s, $1, $2, $3, $4; s = "," }' \
        "$HOME/results"
    printf ']}\n'
}

keep() {
    status=$?
    trap - EXIT
    set +e
    summary "$status" | rclone rcat "$remote/runs/$run/summary.json" || status=3
    tar -C "$private" -czf "$HOME/run.tar.gz" --exclude=./corpus . \
        && rclone copyto "$HOME/run.tar.gz" "$remote/runs/$run/run.tar.gz" || status=3
    # A run stopped before the corpus was restored must not replace it with an empty one.
    if [ "${restored:-no}" = yes ]; then
        tar -C "$private" -czf "$HOME/corpus.tar.gz" corpus \
            && rclone copyto "$HOME/corpus.tar.gz" "$remote/corpus.tar.gz" || status=3
    fi
    echo "run $run: exit $status, ${SECONDS}s in all"
    exit "$status"
}
trap keep EXIT
trap 'exit 143' TERM INT

if [ -n "$(rclone lsf "$remote" --files-only --include corpus.tar.gz)" ]; then
    rclone copyto "$remote/corpus.tar.gz" "$HOME/corpus.tar.gz"
    tar -C "$private" -xzf "$HOME/corpus.tar.gz"
fi
restored=yes

git clone -q --depth 1 --branch "${FUZZ_REF:-main}" \
    "${FUZZ_REPOSITORY:-https://codefloe.com/Vidocq/vidocq.git}" "$HOME/vidocq"
cd "$HOME/vidocq"
commit=$(git rev-parse HEAD)
echo "fuzzing $commit, ${FUZZ_ONLY:-all modules}, on $(nproc) CPUs, ${SECONDS}s after the start"

# The build and the fuzzed code have no use for the storage's credentials.
names=()
while IFS= read -r name; do names+=(-u "$name"); done < <(compgen -e | grep -E '^(CELLAR_|RCLONE_)' || true)
# In the background, so that a stop of the machine is handled at once and what was found is kept.
env "${names[@]}" etc/fuzz/run.sh "${FUZZ_SECONDS:-600}" "$private" > >(tee "$HOME/results") &
wait $!
