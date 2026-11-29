# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# Sourced by a script that starts byj outside `jolt test:byj` — dev/sdk-test.sh,
# dev/acp-interop.sh — to keep it off the person's stores, as the suite's
# runner keeps its own (provenance P-66, byj-uqu6):
#
# - BY_PROJECTS_HOME: a project registry of the run's own, which keeps each
#   project's sessions too (RFC-074, RFC-016). Every byj the run starts
#   registers the project it is given there, not in ~/.brainyard/projects.
# - TMPDIR: the fixtures' projects are made in a temporary directory of the
#   run's own (Node's os.tmpdir(), Python's tempfile), so none is left behind.
#
# Both go when the script exits. `own_homes_check` fails, naming them, when
# the person's registry gained a project while the run ran: a byj the run
# started did not get its home.
own_homes_run=$(mktemp -d "${TMPDIR:-/tmp}/byj-run.XXXXXX")
trap 'rm -rf "$own_homes_run"' EXIT
mkdir -p "$own_homes_run/home" "$own_homes_run/tmp"
own_homes_person="$HOME/.brainyard/projects"
(ls "$own_homes_person" 2>/dev/null || true) | sort > "$own_homes_run/before"
export BY_PROJECTS_HOME="$own_homes_run/home"
export TMPDIR="$own_homes_run/tmp"

own_homes_check() {
  (ls "$own_homes_person" 2>/dev/null || true) | sort > "$own_homes_run/after"
  strays=$(comm -13 "$own_homes_run/before" "$own_homes_run/after")
  if [ -n "$strays" ]; then
    echo "== $(echo "$strays" | wc -l | tr -d ' ') project(s) were registered in your own registry ($own_homes_person) during the run — a byj it started did not get the run's home:" >&2
    echo "$strays" | sed 's/^/   /' >&2
    echo "   (byj project remove SLUG --yes forgets one)" >&2
    return 1
  fi
}
