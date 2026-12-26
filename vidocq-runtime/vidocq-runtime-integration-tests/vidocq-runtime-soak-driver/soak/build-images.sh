#!/usr/bin/env bash
# Builds the two images of the soak test under one tag, from a build of the modules with -Pdist.
#   build-images.sh <tag> [platform, default linux/amd64]
set -euo pipefail
tag=${1:?tag}
platform=${2:-linux/amd64}
driver=$(cd "$(dirname "$0")/.." && pwd)
app=$driver/../vidocq-runtime-soak-app
docker buildx build --load --platform "$platform" -t "vidocq/soak-app:$tag" -f "$app/target/Dockerfile" "$app/target"
docker buildx build --load --platform "$platform" -t "vidocq/soak-driver:$tag" -f "$driver/soak/Dockerfile.driver" "$driver"
