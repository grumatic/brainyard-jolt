#!/usr/bin/env bash
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# Internal identifiers and secrets in this public repository (byj-okw). The
# identifiers — accounts, hosts, people's handles, private repositories — are
# a list kept OUTSIDE the tree, one per line (# starts a comment), matched
# as fixed text, case ignored; a name dev/identifier-check.allowed lists is
# taken off it, with why there. Secrets are gitleaks', over the history,
# when gitleaks is installed; GitHub secret scanning with push protection
# also watches every push. Nothing runs this on its own — not CI, not the
# suite, not a release: a person runs it, before a release or after a large
# change (decided 2026-11-29, RFC-070).
#
#   dev/identifier-check.sh LIST             # the tracked files, as committed
#   dev/identifier-check.sh LIST --history   # every commit, as path and commit
#
# Exits 1 when it found something, naming the file and line (or the commit
# and file); 0 when nothing.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
list="${1:?usage: dev/identifier-check.sh LIST [--history]}"
history="${2:-}"
[ -f "$list" ] || { echo "no list at $list" >&2; exit 2; }
case "$(cd "$(dirname "$list")" && pwd)/" in
  "$root"/*) echo "the list is in the tree, where it would publish what it names; keep it outside $root" >&2; exit 2 ;;
esac

entries() { grep -v -e '^[[:space:]]*#' -e '^[[:space:]]*$' "$1" | sed -e 's/[[:space:]]*#.*$//' -e 's/[[:space:]]*$//' || true; }
patterns="$(mktemp)"
allowed="$(mktemp)"
trap 'rm -f "$patterns" "$allowed"' EXIT
entries "$root/dev/identifier-check.allowed" > "$allowed"
if [ -s "$allowed" ]; then
  entries "$list" | grep -v -x -i -F -f "$allowed" > "$patterns" || true
else
  entries "$list" > "$patterns"
fi
echo "searching for $(wc -l < "$patterns" | tr -d ' ') identifiers ($(wc -l < "$allowed" | tr -d ' ') allowed)"

found=0
if [ ! -s "$patterns" ]; then
  echo "the list names nothing to search for"
elif [ "$history" = "--history" ]; then
  hits="$(git -C "$root" rev-list --all | while read -r c; do
            git -C "$root" grep -l -I -i -F -f "$patterns" "$c" || true
          done | sed 's/^\([0-9a-f]\{12\}\)[0-9a-f]*:/\1 /' | sort -u)"
  if [ -n "$hits" ]; then echo "$hits"; found=1; fi
else
  if git -C "$root" grep -n -I -i -F -f "$patterns" HEAD; then found=1; fi
fi

if command -v gitleaks > /dev/null; then
  gitleaks git --no-banner --redact --log-level warn "$root" || found=1
else
  echo "gitleaks is not installed: no secret search here (brew install gitleaks)"
fi

if [ "$found" = 1 ]; then echo "found: see above"; exit 1; fi
echo "nothing found"
