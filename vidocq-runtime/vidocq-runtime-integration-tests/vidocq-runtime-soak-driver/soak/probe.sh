#!/usr/bin/env bash
# Read-only look at the memory of the Java process of a running container, from a short-lived container of
# our own (the image with the JDK) sharing its process namespace; it may trace only that namespace.
#   probe.sh <app container> <image with a JDK>
set -euo pipefail
app=${1:?container}
jdk=${2:?image}

docker run --rm --pid "container:$app" --network none --user 0 --cap-add SYS_PTRACE --memory 256m \
  --entrypoint bash "$jdk" -c '
    pid=1
    case $(tr "\0" " " < /proc/1/cmdline) in */bin/java\ *) ;; *) echo "pid 1 is not java"; exit 1 ;; esac
    echo "== pid $pid $(date -u +%FT%TZ)"
    echo "== status"; grep -E "^(VmRSS|RssAnon|RssFile|RssShmem|VmSwap|Threads)" /proc/$pid/status
    echo "== heap_info"; jcmd $pid GC.heap_info
    echo "== metaspace"; jcmd $pid VM.metaspace show-loaders=false
    echo "== codecache"; jcmd $pid Compiler.codecache
    echo "== native_memory"; jcmd $pid VM.native_memory summary
    echo "== smaps"; cat /proc/$pid/smaps
  '
