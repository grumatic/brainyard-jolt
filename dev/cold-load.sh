#!/usr/bin/env bash
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# Every namespace must load ON ITS OWN, in a fresh jolt process.
#
# jolt resolves java.time.* only after jolt.time has installed its host shim,
# and clojure.data.json touches DateTimeFormatter at namespace load — so a
# namespace that reaches data.json without jolt.time loaded first throws, and
# throws naming data.json rather than the cause. brainyard.json requires
# jolt.time for exactly this reason. Whether a path is safe depends on LOAD
# ORDER, which the suite cannot see: it loads everything in one process, in one
# order. Only a fresh process for each namespace tells the truth (samizdat's
# dev/cold-load.sh caught this three times).
#
# The list is DERIVED from the source tree, so a new namespace is covered the
# day it lands.
#
# Each namespace still gets a fresh process of its own, but several run at
# once: jolt keeps no compiled cache, so every process compiles its
# namespace's whole dependency closure, and one after another 291 of them
# took ~185 s on a 14-core machine — 22 s twelve at a time (byj-hy03). The
# results are printed in namespace order once all have run.
#
#   dev/cold-load.sh                    # src + test + dev namespaces
#   COLD_LOAD_JOBS=1 dev/cold-load.sh   # one at a time; default: cores less two
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
JOLT="${JOLT:-jolt}"

nses=$(grep -rhoE '^\(ns [a-z][a-z0-9.-]*' src test dev --include='*.clj' | awk '{print $2}' | sort -u)

jobs="${COLD_LOAD_JOBS:-}"
if [ -z "$jobs" ]; then
  cores=$(getconf _NPROCESSORS_ONLN 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 3)
  jobs=$(( cores > 2 ? cores - 2 : 1 ))
fi

dir=$(mktemp -d "${TMPDIR:-/tmp}/cold-load.XXXXXX") || exit 1
trap 'rm -rf "$dir"' EXIT

# One namespace in a fresh process; its result in a file of its own, ok or
# FAIL with the first lines of what it threw.
load_one() {
  local ns=$1 out
  # -A (paths only) not -M: the :test alias's main-opts would run the suite.
  if out=$("$JOLT" -A:dev -e "(require '$ns)" 2>&1); then
    printf 'ok    %s\n' "$ns" > "$dir/$ns.ok"
  else
    printf 'FAIL  %s\n%s\n' "$ns" "$(printf '%s\n' "$out" | head -5 | sed 's/^/      /')" > "$dir/$ns.fail"
  fi
}
export -f load_one
export JOLT dir

# The :dev alias's git deps are fetched once, alone, before the processes
# that all need them start: on a machine that lacks them (a fresh CI runner,
# where the suite ran -M:test and never asked for them) every process cloned
# the same one at once, and one lost the move into ~/.jolt/gitlibs (byj-sr5d).
if ! out=$("$JOLT" -A:dev -e nil 2>&1); then
  printf 'FAIL  the :dev classpath could not be resolved\n%s\n' "$(printf '%s\n' "$out" | head -5 | sed 's/^/      /')"
  exit 1
fi

printf '%s\n' $nses | xargs -P "$jobs" -n 1 bash -c 'load_one "$1"' _

fail=0
n=0
for ns in $nses; do
  n=$((n + 1))
  if [ -f "$dir/$ns.ok" ]; then
    command cat "$dir/$ns.ok"
  elif [ -f "$dir/$ns.fail" ]; then
    command cat "$dir/$ns.fail"
    fail=1
  else
    printf 'FAIL  %s\n      it did not run\n' "$ns"
    fail=1
  fi
done
printf '%d namespaces, %d at a time, in %d s\n' "$n" "$jobs" "$SECONDS"
exit $fail
