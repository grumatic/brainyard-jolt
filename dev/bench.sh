#!/usr/bin/env bash
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# byj on a public coding benchmark, through Harbor (RFC-077): each task in
# its own container, graded by the task's own tests, byj reached only by
# `byj acp` (dev/bench/byj_agent.py).
#
#   dev/bench.sh BENCH SUBSET [harbor run options…]
#
#   BENCH   tb   Terminal-Bench 2.1           (terminal-bench/terminal-bench-2-1)
#           swe  SWE-bench Verified           (swe-bench/swe-bench-verified)
#   SUBSET  a list under dev/bench/subsets/ (tb-starter, tb-valid, swe-starter),
#           a file of task names, or `all`
#
# Environment:
#   MODEL        <provider>/<model> for byj -p/-m (default anthropic/claude-sonnet-5-5),
#                or `mock`, which spends nothing
#   BYJ_BIN      a Linux x86_64 build of byj to upload into each container, or
#   BYJ_RELEASE  a release tag whose linux-amd64 binary the container fetches
#                (default: the latest release)
#   ATTEMPTS     trials per task (default 1)
#   CONCURRENCY  trials at once (default 2)
#   OUT          where Harbor writes the job (default target/bench)
#   JOB          the job's name (default BENCH-SUBSET-<time>)
# The provider's key (ANTHROPIC_API_KEY, OPENAI_API_KEY, …) is read from
# the environment as each command runs; it is never written to the job.
#
# Needs Docker and Harbor ($HARBOR_VERSION: uv tool install harbor==…).
# Prints the job directory last; dev/bench/summary.py reads it.
set -euo pipefail

HARBOR_VERSION=0.27.0
root=$(cd "$(dirname "$0")/.." && pwd)

usage() { sed -n '5,30p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }
[ $# -ge 2 ] || usage
bench=$1 subset=$2
shift 2

case "$bench" in
  tb)  dataset=terminal-bench/terminal-bench-2-1 prefix=terminal-bench/ ;;
  swe) dataset=swe-bench/swe-bench-verified prefix=swe-bench/ ;;
  *) echo "bench: BENCH is tb or swe, not '$bench'" >&2; exit 2 ;;
esac

command -v harbor >/dev/null || { echo "bench: harbor is not on PATH: uv tool install harbor==$HARBOR_VERSION" >&2; exit 1; }
have=$(harbor --version 2>/dev/null | tail -1)
if [ "$have" != "$HARBOR_VERSION" ]; then
  # byj_agent.py leans on AcpAgent's internals (its install step's text)
  echo "bench: harbor $have, where this was written against $HARBOR_VERSION" >&2
fi
docker info >/dev/null 2>&1 || { echo "bench: Docker is not running" >&2; exit 1; }

include=()
if [ "$subset" != all ]; then
  file=$subset
  [ -f "$file" ] || file="$root/dev/bench/subsets/$subset.txt"
  [ -f "$file" ] || file="$root/dev/bench/subsets/$bench-$subset.txt"
  [ -f "$file" ] || { echo "bench: no subset '$subset' (dev/bench/subsets/: $(cd "$root/dev/bench/subsets" && ls | sed 's/\.txt$//' | tr '\n' ' '))" >&2; exit 2; }
  while read -r t; do
    case "$t" in ''|'#'*) continue ;; esac
    include+=(-i "$prefix$t")
  done < "$file"
  [ ${#include[@]} -gt 0 ] || { echo "bench: $file names no task" >&2; exit 2; }
fi

model=${MODEL:-anthropic/claude-sonnet-5-5}
build=()
if [ -n "${BYJ_BIN:-}" ]; then
  build=(--ak "byj_bin=$BYJ_BIN")
else
  rel=${BYJ_RELEASE:-$(gh release view --repo grumatic/brainyard-jolt --json tagName -q .tagName 2>/dev/null || true)}
  [ -n "$rel" ] || { echo "bench: set BYJ_BIN or BYJ_RELEASE" >&2; exit 2; }
  build=(--ak "release=$rel")
fi

# the images are linux/amd64: on an arm64 host they are emulated, and the
# agent's setup (a Python and the ACP runner) outran Harbor's 360 s once
# (RFC-077 "Measurements")
slow=()
case "$(uname -m)" in arm64|aarch64) slow=(--agent-setup-timeout-multiplier 3) ;; esac

out=${OUT:-$root/target/bench}
job=${JOB:-$bench-$(basename "${subset%.txt}")-$(date -u +%Y%m%dT%H%M%SZ)}
mkdir -p "$out"

PYTHONPATH="$root/dev/bench${PYTHONPATH:+:$PYTHONPATH}" \
  harbor run -d "$dataset" ${include[@]+"${include[@]}"} \
    -a byj_agent:ByjAgent -m "$model" "${build[@]}" \
    -k "${ATTEMPTS:-1}" -n "${CONCURRENCY:-2}" ${slow[@]+"${slow[@]}"} \
    -o "$out" --job-name "$job" -y "$@"

echo "$out/$job"
