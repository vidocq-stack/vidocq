#!/usr/bin/env bash
# fastbuild.sh — a parallel build of the monorepo that a developer can trust.
#
#   ./fastbuild.sh [--tests] [--changed] [--no-clean] [--threads N] [--repo DIR] [--goal GOAL] [-- MAVEN ARGS...]
#
#   --tests        run the tests (default: skipped)
#   --changed      only what the branch changed since origin/main and what depends on it (gitflow-incremental-
#                  builder). Fetch first. Not in a git worktree: the builder cannot read one and builds everything.
#   --no-clean     keep target/ (default: clean first). Maven copies resources but never removes them, so without
#                  clean a deleted file, a META-INF/services for one, still reaches the jar.
#   --threads N    Maven's -T (default 1C: one thread per core)
#   --repo DIR     the local Maven repository (default: Maven's own). An agent builds a branch into a scratch one.
#   --goal GOAL    default install
#   -- ...         passed to Maven as they are (-pl, -P, -D...)
#
# Why it is safe: every module that compiles with an annotation processor of the reactor (vauban-processor, the
# *-codegen bundles of the runtime...) also names it as a dependency of its maven-compiler-plugin, which Maven orders
# the reactor by; .forgejo/scripts/check-processor-order.py keeps it so. Before that, a plain -T started modules
# before their processor was built.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

tests=false changed=false clean=true threads=1C repo="" goal=install extra=()
while (($#)); do
  case "$1" in
    --tests) tests=true ;;
    --changed) changed=true ;;
    --no-clean) clean=false ;;
    --threads) threads="$2"; shift ;;
    --repo) repo="$2"; shift ;;
    --goal) goal="$2"; shift ;;
    --) shift; extra=("$@"); break ;;
    -h|--help) sed -n '2,15p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "fastbuild.sh: unknown option $1 (--help)" >&2; exit 2 ;;
  esac
  shift
done

maven=(./mvnw -B -ntp)
# -B turns colours off: keep them when a person reads the output.
[[ -t 1 ]] && maven+=(-Dstyle.color=always)
[[ -n "$repo" ]] && maven+=("-Dmaven.repo.local=$repo" "-Dmaven.repo.local.tail=$HOME/.m2/repository")

start=$SECONDS
args=("$goal")
$clean && args=(clean "$goal")
$tests || args+=(-DskipTests)
if $changed; then
  if [[ -f .git ]]; then
    echo "fastbuild: --changed ignored: this is a git worktree, which gitflow-incremental-builder cannot read" >&2
  else
    args+=(-Dgib.disable=false)
  fi
fi
echo "fastbuild: ${args[*]} with -T $threads"
"${maven[@]}" -T "$threads" "${args[@]}" "${extra[@]}"
echo "fastbuild: done in $((SECONDS - start)) s"
