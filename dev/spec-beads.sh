#!/usr/bin/env bash
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# Do the RFCs name beads that are what they say (byj-l4x.1)?
#
# A known gap names the bead that will close it, and closing the bead is to
# remove the line (AGENTS.md "Specs"); nothing made the line follow, and the
# review of 2026-11-28 found about 115 known-gap lines, many for work that
# had shipped, and cited ids in no tracker. This reads every byj id in
# docs/RFCS and docs/divergences.md, by exact id — bd matches a prefix, so
# `bd show byj-gly.37` opens byj-gly.373 — and fails on:
#
#   - a known gap — a bullet or table row of a "Known gaps" section, with its
#     indented lines — none of whose beads is open here, or that names no
#     bead and no GitHub issue (#n): only the beads still open at publication
#     were moved here (AGENTS.md "Issues"), so a gap's bead that is not here
#     was closed before, and an id beside the gap's own bead is context;
#   - an id cited anywhere that cannot exist: a child of a bead made here
#     (created on or after the move, 2026-11-11), which the database does
#     not hold — every child of such a bead is here.
#
# Any other id not here is the earlier tracker's history and is not checked.
#
# Not a test: `jolt test:byj` is hermetic and CI has no beads database, so
# this is run by hand — after closing beads, and before believing what an
# RFC's known gaps say. RFC-008's known gaps are what of brainyard is still to
# port, so it also answers whether the roadmap is current.
#
#   dev/spec-beads.sh
#
# Exits 1 when a line and its bead disagree.
set -uo pipefail
cd "$(dirname "$0")/.."
command -v bd >/dev/null || { echo "bd not on PATH"; exit 2; }

beads="$(mktemp)"
trap 'rm -f "$beads"' EXIT
bd list --all --limit 0 --json > "$beads" || { echo "bd list failed"; exit 2; }

python3 - "$beads" docs/RFCS/*.md docs/divergences.md <<'PY'
import json, re, sys
beads = {b["id"]: b for b in json.load(open(sys.argv[1]))}
made_here = {i for i, b in beads.items() if b.get("created_at", "")[:10] >= "2026-11-11"}
open_here = {i for i, b in beads.items() if b["status"] != "closed"}
ID = re.compile(r"\bbyj-[a-z0-9]{3,}(?:\.\d+)*\b")
GH = re.compile(r"(?<![\w&])#\d+\b")
problems = []
for path in sys.argv[2:]:
    in_gaps, items = False, []
    for n, line in enumerate(open(path, encoding="utf-8"), 1):
        if line.startswith("#"):
            in_gaps = bool(re.match(r"#+\s+Known gaps", line))
            continue
        for i in sorted(set(ID.findall(line))):
            parent = i.rsplit(".", 1)[0] if "." in i else None
            if i not in beads and parent in made_here:
                problems.append((path, n, i, f"no such bead: {parent} was made here and has no child {i}"))
        if in_gaps:
            if re.match(r"[-*|] ", line) and not line.startswith("|---"):
                items.append([n, line])
            elif items and line.strip() and line[:1] in " \t":
                items[-1][1] += line
    for n, text in items:
        ids = sorted(set(ID.findall(text)))
        if text.startswith("| Gap") or text.startswith("| gap"):
            continue
        if any(i in open_here for i in ids) or GH.search(text):
            continue
        if not ids:
            problems.append((path, n, "-", "a known gap that names no bead or issue"))
        else:
            gone = ", ".join(f"{i} ({beads[i]['status']})" if i in beads else f"{i} (not here)" for i in ids)
            problems.append((path, n, ids[0], f"a known gap none of whose beads is open: {gone}"))
for path, n, i, why in problems:
    print(f"{path}:{n}: {i} — {why}")
print(f"\n{len(problems)} line(s) disagree with their beads" if problems else "the specs' beads agree")
sys.exit(1 if problems else 0)
PY
