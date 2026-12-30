#!/usr/bin/env bash
# Runs one soak and leaves its raw series in <results>: samples.csv, errors.log, watch.log (anomalies and hourly
# medians, written during the run), app.log, verdict.txt, run.txt.
# Needs compose.yml and probe.sh beside it and the two images vidocq/soak-{app,driver}:<tag>.
#   run.sh <tag> <duration, ISO-8601: PT30M, PT12H> <results directory>
# SOAK_RELEASE=true judges the memory with the margins of a release run (RSS +16 MiB, live heap +2 MiB).
# SOAK_FORCED_GC=false leaves the collector alone during the load; its log is <results>/gc/gc.log either way.
# Exit status: 0 passed, 1 failed, 2 too short to judge.
set -euo pipefail
tag=${1:?tag}
duration=${2:?duration}
results=${3:?results directory}
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$results/tls" "$results/gc"
# The application image runs unprivileged and writes its GC log there.
chmod 777 "$results/gc"
results=$(cd "$results" && pwd)
# A throwaway certificate for this run, readable by the unprivileged user of the application image.
openssl req -x509 -newkey rsa:2048 -nodes -days 7 -subj /CN=app -addext subjectAltName=DNS:app \
    -keyout "$results/tls/key.pem" -out "$results/tls/cert.pem" 2>/dev/null
chmod 644 "$results/tls/key.pem" "$results/tls/cert.pem"
# The driver writes in the results directory, and this script adds to its files: both are the same user.
DRIVER_USER=$(id -u):$(id -g)
export TAG=$tag DURATION=$duration RESULTS=$results DRIVER_USER
compose=(docker compose -p "soak-$tag" -f "$here/compose.yml")
probes=
trap '[[ -n $probes ]] && kill "$probes" 2>/dev/null; "${compose[@]}" down -t 30 >/dev/null 2>&1' EXIT

{ echo "tag $tag"; echo "duration $duration"; echo "forced GC ${SOAK_FORCED_GC:-true}"; echo "release margins ${SOAK_RELEASE:-false}"; echo "start $(date -u +%FT%TZ)"; docker version -f 'docker {{.Server.Version}} {{.Server.Arch}}'; } > "$results/run.txt"
"${compose[@]}" up -d
driver=$("${compose[@]}" ps -aq driver)
app=$("${compose[@]}" ps -aq app)
# Where the memory of the application's process is, a minute after the start and then once an hour:
# results/memory/<hour>.txt. The first reading falls in the warm-up: attaching starts a thread that stays, and the
# verdict must not see it appear.
mkdir -p "$results/memory"
( hour=0
  sleep 60
  while true; do
      bash "$here/probe.sh" "$app" "vidocq/soak-driver:$tag" > "$results/memory/$hour.txt" 2>&1 || true
      hour=$((hour + 1))
      sleep 3600
  done ) &
probes=$!
status=$(docker wait "$driver")
# A last reading of the memory, the application still running.
bash "$here/probe.sh" "$app" "vidocq/soak-driver:$tag" > "$results/memory/end.txt" 2>&1 || true

state=$(docker inspect -f 'running={{.State.Running}} oomKilled={{.State.OOMKilled}} restarts={{.RestartCount}}' "$app")
docker logs "$app" > "$results/app.log" 2>&1
docker logs "$driver" > "$results/driver.log" 2>&1
errors=$(grep -cE '\[ERROR\]|\[SEVERE\]|java\.lang\.OutOfMemoryError|Exception in thread' "$results/app.log" || true)
{ echo "end $(date -u +%FT%TZ)"; echo "application $state"; echo "error lines in app.log $errors"; } >> "$results/run.txt"

if [[ $state != "running=true oomKilled=false restarts=0" || $errors -gt 0 ]]; then
    echo "FAIL the application: $state, $errors error lines in app.log" >> "$results/verdict.txt"
    status=1
fi
cat "$results/verdict.txt" "$results/run.txt"
exit "$status"
