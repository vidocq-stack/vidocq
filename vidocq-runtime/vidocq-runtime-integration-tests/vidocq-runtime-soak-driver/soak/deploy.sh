#!/usr/bin/env bash
# Copies the two images of a tag and the run files to a host reached over SSH. It starts nothing there: it prints the
# command that does. Build the images first with build-images.sh <tag> linux/amd64.
#   deploy.sh <tag> <ssh target, user@host>
set -euo pipefail
tag=${1:?tag}
host=${2:?ssh target}
here=$(cd "$(dirname "$0")" && pwd)
directory=soak/$tag

docker save "vidocq/soak-app:$tag" "vidocq/soak-driver:$tag" | gzip -1 | ssh "$host" 'gunzip | docker load'
ssh "$host" "mkdir -p $directory"
scp "$here/compose.yml" "$here/run.sh" "$here/probe.sh" "$host:$directory/"

echo
echo "Launch of a release run (12 h, detached):"
echo "  ssh $host 'cd $directory && SOAK_RELEASE=true nohup setsid ./run.sh $tag PT12H results > run.out 2>&1 < /dev/null &'"
echo "Raw series: $host:$directory/results/ (samples.csv, errors.log and watch.log grow during the run)"
echo "Stop early: ssh $host 'docker compose -p soak-$tag -f $directory/compose.yml down'"
