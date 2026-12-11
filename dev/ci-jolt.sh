#!/bin/sh
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# jolt for a GitHub Actions job (ci.yml, nightly.yml, bench.yml): the version
# the suite was verified against (dev/jolt-verified.edn), jolt's Linux release
# for the runner's architecture (x86_64 or aarch64, byj-idr1), checked against
# its own .sha256, and put on the job's PATH ($GITHUB_PATH).
# One script, so each job that runs jolt installs the same one.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
v=$(sed -nE 's/.*:jolt "(v[^"]+)".*/\1/p' "$root/dev/jolt-verified.edn")
name="jolt-${v}-$(uname -m)-linux"
base="https://github.com/jolt-lang/jolt/releases/download/${v}"
echo "jolt ${v}: ${base}/${name}.tar.gz"
curl -fsSL -o "$RUNNER_TEMP/jolt.tgz" "${base}/${name}.tar.gz"
want=$(curl -fsSL "${base}/${name}.tar.gz.sha256" | cut -d' ' -f1)
got=$(sha256sum "$RUNNER_TEMP/jolt.tgz" | cut -d' ' -f1)
if [ -z "$want" ] || [ "$want" != "$got" ]; then
  echo "::error::${name}.tar.gz: checksum ${got}, expected ${want}"
  exit 1
fi
echo "sha256 ${got}: matches ${name}.tar.gz.sha256"
tar xzf "$RUNNER_TEMP/jolt.tgz" -C "$RUNNER_TEMP"
echo "$RUNNER_TEMP/${name}" >> "$GITHUB_PATH"
