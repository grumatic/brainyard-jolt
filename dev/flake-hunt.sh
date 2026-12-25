#!/usr/bin/env bash
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# Run the suite N times and KEEP the output of any run that failed — the only
# way a 4%-per-run flake gets diagnosed instead of waved through (byj-mvd).
#
#   dev/flake-hunt.sh 20            # 20 runs, failures saved under target/flake/
set -u
n="${1:-10}"
out="${2:-target/flake}"
mkdir -p "$out"
fails=0
for i in $(seq 1 "$n"); do
  f="$out/run-$i.out"
  # by its exit status: what a suite guard fails (a turn kept here, a stray
  # project) prints no FAIL in, and such a run was deleted as a pass (byj-urq2)
  jolt test:byj > "$f" 2>&1
  status=$?
  line="$(tail -1 "$f")"
  if [ "$status" -ne 0 ]; then
    fails=$((fails + 1))
    echo "run $i: FAILED (exit $status) — kept $f"
    if grep -q 'FAIL in\|ERROR in' "$f"; then
      grep -A6 'FAIL in\|ERROR in' "$f" | head -20
    else
      tail -20 "$f"
    fi
  else
    echo "run $i: $line"
    rm -f "$f"
  fi
done
echo
echo "$fails of $n runs failed; failing output kept under $out/"
[ "$fails" -eq 0 ]
