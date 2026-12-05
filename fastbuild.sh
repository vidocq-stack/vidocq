#!/usr/bin/env bash
# fastbuild.sh — a parallel build of the monorepo that a developer can trust.
#
#   ./fastbuild.sh [--tests] [--changed] [--threads N] [--repo DIR] [--goal GOAL] [-- MAVEN ARGS...]
#
#   --tests        run the tests (default: skipped)
#   --changed      only what the branch changed since origin/main and what depends on it (gitflow-incremental-
#                  builder). Fetch first. Not in a git worktree: the builder cannot read one and builds everything.
#   --threads N    Maven's -T (default 1C: one thread per core)
#   --repo DIR     the local Maven repository (default: Maven's own). An agent builds a branch into a scratch one.
#   --goal GOAL    default install
#   -- ...         passed to Maven as they are (-pl, -P, -D...)
#
# Why two passes: 36 modules of the reactor are annotation processors or code generation bundles that others name
# in <annotationProcessorPaths> (vauban-processor, the *-codegen bundles of the runtime, cassini-processor...).
# Maven does not order the reactor by those paths, so a parallel build (-T) starts modules before their processor is
# built: it fails on an empty repository, or, worse, compiles with an older processor found in the repository.
# Pass 1 installs those modules and what they need, without tests, one at a time: some of them name a processor of
# the set in their own <annotationProcessorPaths> (the runtime's parent gives vidocq-runtime-core-codegen to the
# modules vidocq-runtime-core-codegen needs), so only the reactor's own order builds them right. Pass 2 builds
# everything in parallel.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

tests=false changed=false threads=1C repo="" goal=install extra=()
while (($#)); do
  case "$1" in
    --tests) tests=true ;;
    --changed) changed=true ;;
    --threads) threads="$2"; shift ;;
    --repo) repo="$2"; shift ;;
    --goal) goal="$2"; shift ;;
    --) shift; extra=("$@"); break ;;
    -h|--help) sed -n '2,13p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "fastbuild.sh: unknown option $1 (--help)" >&2; exit 2 ;;
  esac
  shift
done

maven=(./mvnw -B -ntp)
[[ -n "$repo" ]] && maven+=("-Dmaven.repo.local=$repo" "-Dmaven.repo.local.tail=$HOME/.m2/repository")

# The reactor modules named in an <annotationProcessorPaths> of another module, as folders for -pl.
processors=$(python3 - <<'PY'
import re
from pathlib import Path
artifact = re.compile(r"<artifactId>\s*([^<\s]+)\s*</artifactId>")
folders, named = {}, set()
for pom in Path(".").rglob("pom.xml"):
    parts = pom.parent.parts
    if "src" in parts or "target" in parts or any(p.startswith(".") for p in parts):
        continue
    text = pom.read_text(encoding="utf-8", errors="replace")
    own = artifact.search(re.sub(r"<parent>.*?</parent>", "", text, count=1, flags=re.S))
    if own:
        folders[own.group(1)] = pom.parent.as_posix()
    for paths in re.findall(r"<annotationProcessorPaths[^>]*>(.*?)</annotationProcessorPaths>", text, re.S):
        named.update(artifact.findall(paths))
print(",".join(sorted(folders[a] for a in named if a in folders)))
PY
)

start=$SECONDS
echo "fastbuild: pass 1, the $(tr ',' '\n' <<<"$processors" | grep -c .) annotation processor modules and what they need"
# Pass 1 takes the -D and -P of MAVEN ARGS, not a -pl or a goal of its own.
pass1_extra=()
for arg in "${extra[@]}"; do
  [[ "$arg" == -D* || "$arg" == -P* ]] && pass1_extra+=("$arg")
done
"${maven[@]}" install -DskipTests -Dgib.disable=true -pl "$processors" -am -q "${pass1_extra[@]}"
echo "fastbuild: pass 1 done in $((SECONDS - start)) s"

pass2=("$goal")
$tests || pass2+=(-DskipTests)
if $changed; then
  if [[ -f .git ]]; then
    echo "fastbuild: --changed ignored: this is a git worktree, which gitflow-incremental-builder cannot read" >&2
  else
    pass2+=(-Dgib.disable=false)
  fi
fi
echo "fastbuild: pass 2, ${pass2[*]} with -T $threads"
"${maven[@]}" -T "$threads" "${pass2[@]}" "${extra[@]}"
echo "fastbuild: done in $((SECONDS - start)) s"
