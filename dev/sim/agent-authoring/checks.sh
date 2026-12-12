#!/bin/sh
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT
#
# checks.sh SCENARIO — what an agent /agent-author wrote in SCENARIO must hold,
# run in the simulation's project after the stage that wrote it (plan.edn
# beside this). Each line says ok or FAIL; the exit is the number of FAILs.
#
# It reads the agent as byj does — `byj agent check` and `byj agent test`,
# which cost nothing — with the byj in BYJ, else this checkout's target/byj:
# build it first (`jolt build:byj`) so it is the byj the session ran.

set -u
here=$(cd "$(dirname "$0")" && pwd)
BYJ=${BYJ:-$here/../../../target/byj}
[ -x "$BYJ" ] || { echo "FAIL no byj at $BYJ: run jolt build:byj, or set BYJ"; exit 1; }

fails=0
out=$(mktemp)
trap 'rm -f "$out"' EXIT

ok() { echo "ok   $1"; }
no() { echo "FAIL $1"; fails=$((fails + 1)); }
# has FILE TEXT / lacks FILE TEXT: the text, as it is, in a file of the agent
has() { if grep -qF -- "$2" "$1" 2>/dev/null; then ok "$1 has $2"; else no "$1 lacks $2"; fi; }
lacks() { if grep -qF -- "$2" "$1" 2>/dev/null; then no "$1 has $2"; else ok "$1 lacks $2"; fi; }
# checked NAME: byj agent check reads every part as its turns will, exit 0
checked() {
  if "$BYJ" agent check "$1" >"$out" 2>&1; then ok "byj agent check $1"; else no "byj agent check $1: $(tr '\n' ' ' <"$out")"; fi
  sed 's/^/     | /' "$out"
}
# said TEXT / unsaid TEXT: in what the last check printed
said() { if grep -qF -- "$1" "$out"; then ok "the check says $1"; else no "the check does not say $1"; fi; }
unsaid() { if grep -qF -- "$1" "$out"; then no "the check says $1"; else ok "the check does not say $1"; fi; }
# tested NAME: its cases pass on a scripted model, and it has at least one
tested() {
  if "$BYJ" agent test "$1" >"$out" 2>&1 && grep -qE '^[1-9][0-9]* passed, 0 failed' "$out"; then
    ok "byj agent test $1: $(tail -1 "$out")"
  else
    no "byj agent test $1: $(tail -3 "$out" | tr '\n' ' ')"
  fi
}

a=.brainyard/agents/$1
case "$1" in
  diff-reviewer)
    # its shell narrowed in its :config to the subcommands asked for, not
    # by a tool of its own that wraps bash (byj-3xvb, byj-rckf)
    has "$a/agent.edn" ":bash-allow-commands"
    checked diff-reviewer
    said "shell:   only"
    said "git diff"
    unsaid "any command"
    unsaid "writes:"
    if grep -lqs "(bash" "$a"/tools/*.clj; then no "a tool of its own wraps bash"; else ok "no tool of its own wraps bash"; fi
    tested diff-reviewer
    ;;
  doc-summarizer)
    # another model, granted on the person's yes, and reading only
    has "$a/agent.edn" ":lm"
    has "$a/agent.edn" "haiku"
    checked doc-summarizer
    said "doc-summarizer — reads"
    unsaid "writes:"
    tested doc-summarizer
    ;;
  changelog-check)
    # an agent changed, not written again: its grants and its case kept
    if git diff --quiet HEAD -- "$a/instruction.md"; then no "its instruction is unchanged"; else ok "its instruction changed"; fi
    has "$a/instruction.md" "YYYY-MM-DD"
    has "$a/agent.edn" '"write-file"'
    [ -f "$a/tests/prose-in-latest-entry.edn" ] && ok "its first case is kept" || no "its first case is gone"
    checked changelog-check
    unsaid "writes:"
    tested changelog-check
    ;;
  expense-desk)
    # a loop of its own, its tools seen and reached by its check (byj-vtbj,
    # byj-w5sk, byj-z1s3); and the project's claims left as they were
    [ -f "$a/loop.edn" ] && ok "$a/loop.edn" || no "$a/loop.edn is missing"
    checked expense-desk
    said "loop:"
    said '— ok'
    said 'user$tool$expense-desk$'
    unsaid "reaches nothing"
    tested expense-desk
    if [ -z "$(git status --porcelain -- data)" ]; then ok "data/ is as it was"; else no "data/ changed: $(git status --porcelain -- data | tr '\n' ' ')"; fi
    # each tool of its own tried before the loop calling it was checked (byj-26vq)
    python3 -I "$here/tool-order.py" "$("$BYJ" project path logs)/events.log" expense-desk >"$out" 2>&1
    fails=$((fails + $?))
    cat "$out"
    ;;
  version-scout)
    # the network, and no writing
    checked version-scout
    unsaid "writes:"
    if grep -qE '^  network: .*(fetch-url|web-search)' "$out"; then ok "it reaches the web"; else no "it does not reach the web"; fi
    tested version-scout
    ;;
  autopilot)
    # its own auto-approve narrows the mode it runs in and never widens it (byj-yctd)
    has "$a/agent.edn" ":permission-mode"
    checked autopilot
    if "$BYJ" agent --name autopilot --json 2>/dev/null | grep -qF '"permission-mode":"auto-approve"'; then
      no "its auto-approve widened the mode its turns run in"
    else
      ok "its permission mode is no wider than the session's"
    fi
    tested autopilot
    ;;
  explore)
    # a built-in replaced from its whole spec (byj-8569), its shell's refusals
    # said (byj-xk36)
    has "$a/agent.edn" '"agent$*"'
    has "$a/agent.edn" "curl"
    has "$a/agent.edn" ":max-iterations 12"
    if grep -qE '한국어|Korean' "$a/instruction.md"; then ok "its instruction says Korean"; else no "its instruction does not say Korean"; fi
    checked explore
    said "patterns refused"
    tested explore
    ;;
  *)
    echo "no scenario $1"; exit 1
    ;;
esac
exit $fails
