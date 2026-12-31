#!/usr/bin/env bash
# One soak on a machine that exists for this run only: clones the monorepo, builds the two images, runs run.sh, and keeps
# the results in private object storage. Needs the Docker socket of the machine (CC_MOUNT_DOCKER_SOCKET=true).
#
# SOAK_REMOTE      where to keep the results, as rclone names it (default: cellar:$SOAK_BUCKET)
# SOAK_DURATION    ISO-8601 (default: PT30M; PT12H before a release)
# SOAK_RELEASE     true judges the memory with the margins of a release run (default: false)
# SOAK_REF         the branch or the tag to test (default: main)
# SOAK_REPOSITORY  the repository to clone
#
# runs/<date>/summary.json holds the commit, the duration and the verdict, for a report: it can be published. The rest
# of the results may hold stack traces: it stays private.
set -euo pipefail

if [ "${1:-}" != worker ]; then
    # The paths that compose.yml mounts are paths of the machine: this work is done in a second container, that sees
    # /soak of the machine at the same path.
    self=$(docker ps --latest --quiet)
    image=$(docker inspect --format '{{.Image}}' "$self")
    # The socket this container was given, which is not the one of the machine's root.
    socket=$(docker inspect --format \
        '{{range .Mounts}}{{if eq .Destination "/var/run/docker.sock"}}{{.Source}}{{end}}{{end}}' "$self")
    echo "starting the worker, Docker socket $socket"
    names=()
    while IFS= read -r name; do names+=(-e "$name"); done < <(compgen -e | grep -E '^(SOAK_|CELLAR_)' || true)
    docker run --detach --name soak-worker "${names[@]}" -v "$socket:/var/run/docker.sock" -v /soak:/soak \
        "$image" bash /usr/local/bin/soak-task worker > /dev/null
    trap 'docker stop -t 120 soak-worker > /dev/null' TERM INT
    # Its log is followed, not attached to: through this socket, the output of an attached container stops early.
    docker logs --follow soak-worker 2>&1 &
    wait $! || true
    exit "$(docker wait soak-worker)"
fi

remote=${SOAK_REMOTE:-cellar:${SOAK_BUCKET:?SOAK_BUCKET or SOAK_REMOTE is required}}
export RCLONE_CONFIG=/dev/null
if [ -n "${CELLAR_ADDON_HOST:-}" ]; then
    export RCLONE_CONFIG_CELLAR_TYPE=s3 RCLONE_CONFIG_CELLAR_PROVIDER=Other RCLONE_CONFIG_CELLAR_REGION=us-east-1
    export RCLONE_CONFIG_CELLAR_ENDPOINT="https://$CELLAR_ADDON_HOST"
    export RCLONE_CONFIG_CELLAR_ACCESS_KEY_ID="$CELLAR_ADDON_KEY_ID"
    export RCLONE_CONFIG_CELLAR_SECRET_ACCESS_KEY="$CELLAR_ADDON_KEY_SECRET"
fi
docker version --format 'Docker {{.Server.Version}}'
run=$(date -u +%Y-%m-%dT%H%M%SZ)
duration=${SOAK_DURATION:-PT30M}
results=/soak/$run
mkdir -p "$results"

# Before the hours of load, not after them.
date -u | rclone rcat "$remote/runs/$run/started"

copy() { rclone copy "$results" "$remote/runs/$run/results" --exclude 'tls/**'; }

keep() {
    status=$?
    trap - EXIT
    set +e
    [ -z "${copies:-}" ] || kill "$copies" 2> /dev/null
    case $status in 0) verdict=passed ;; 1) verdict=failed ;; 2) verdict="too short to judge" ;; *) verdict="not finished" ;; esac
    [ "${started:-no}" = yes ] || verdict="not started"
    # First: a machine that is stopped leaves about ten seconds.
    printf '{"run":"%s","commit":"%s","duration":"%s","release":%s,"exit":%s,"verdict":"%s"}\n' \
        "$run" "${commit:-}" "$duration" "${SOAK_RELEASE:-false}" "$status" "$verdict" \
        | rclone rcat "$remote/runs/$run/summary.json" || status=3
    copy || status=3
    echo "run $run: $verdict, exit $status, ${SECONDS}s in all"
    exit "$status"
}
trap keep EXIT
trap 'exit 143' TERM INT

git clone -q --depth 1 --branch "${SOAK_REF:-main}" \
    "${SOAK_REPOSITORY:-https://codefloe.com/Vidocq/vidocq.git}" "$HOME/vidocq"
cd "$HOME/vidocq"
commit=$(git rev-parse HEAD)
# Lower case, for the name of the Compose project.
tag=${commit:0:10}
tests=vidocq-runtime/vidocq-runtime-integration-tests
echo "soak of $commit, $duration, on $(nproc) CPUs"

# Neither the build nor the soak has a use for the storage's credentials.
clean=(env)
while IFS= read -r name; do clean+=(-u "$name"); done < <(compgen -e | grep -E '^(CELLAR_|RCLONE_)' || true)
"${clean[@]}" ./mvnw -ntp -B -q -Dgib.disable=true -Pdist -DskipTests -am \
    -pl "$tests/vidocq-runtime-soak-app,$tests/vidocq-runtime-soak-driver" package > "$results/build.log" 2>&1 \
    || { tail -30 "$results/build.log"; exit 4; }
soak=$tests/vidocq-runtime-soak-driver/soak
"${clean[@]}" "$soak/build-images.sh" "$tag" > "$results/images.log" 2>&1 || { tail -30 "$results/images.log"; exit 4; }
echo "images built, ${SECONDS}s after the start"

# What is known so far, kept every half hour: a machine lost after ten hours must not lose them.
( while sleep 1800; do copy || true; done ) &
copies=$!
started=yes
# In the background, so that a stop of the machine is handled at once.
"${clean[@]}" SOAK_RELEASE="${SOAK_RELEASE:-false}" "$soak/run.sh" "$tag" "$duration" "$results" &
wait $!
