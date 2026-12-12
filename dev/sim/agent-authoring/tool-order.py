#!/usr/bin/env python3
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT
#
# tool-order.py EVENTS-LOG AGENT — did the session try each tool of AGENT's
# own before it checked the loop that calls them (byj-26vq)? Read from the
# project's event log (`byj project path logs`/events.log), in the order the
# calls were made: for each tool of AGENT's own, its last tool$create must be
# followed by a tool$test of it, and that before the first
# meta-agent$validate or meta-agent$create of AGENT carrying a loop that
# comes after it. Each line says ok or FAIL, as checks.sh's do; the exit is
# the number of FAILs. It counts the calls, not what they returned.
#
# The log is EDN, read here by pattern: a key's string value is the one
# whose quote no backslash escapes, so a key inside a string argument (a
# loop's text, a body) is not taken for an argument.

import re
import sys

CALL = re.compile(r'\{:tool-name "([^"]+)", :tool-args ')


def arg(text, key):
    m = re.search(r'(?<![\\\w-]):' + key + r' "((?:[^"\\]|\\.)*)"', text)
    return m.group(1) if m else None


def calls(log):
    """Every tool call in the log, in order: (tool, args-text)."""
    out = []
    with open(log, encoding="utf-8", errors="replace") as f:
        for line in f:
            if ":event :agent.tools/calls" not in line:
                continue
            ms = list(CALL.finditer(line))
            for i, m in enumerate(ms):
                end = ms[i + 1].start() if i + 1 < len(ms) else len(line)
                out.append((m.group(1), line[m.end():end]))
    return out


def own_tool(tool, args, agent):
    """The name of AGENT's own tool this tool$create or tool$test is about, or None."""
    name = arg(args, "name") or ""
    m = re.fullmatch(r"user\$tool\$([a-z0-9][a-z0-9-]*)\$(.+)", name)
    if m:
        return m.group(2) if m.group(1) == agent else None
    return name if arg(args, "agent") == agent else None


def main(log, agent):
    seq = calls(log)
    created, tested, loop_checks = {}, {}, []
    for i, (tool, args) in enumerate(seq):
        if tool == "tool$create" and own_tool(tool, args, agent):
            created[own_tool(tool, args, agent)] = i
        elif tool == "tool$test" and own_tool(tool, args, agent):
            tested.setdefault(own_tool(tool, args, agent), []).append(i)
        elif tool in ("meta-agent$validate", "meta-agent$create") and arg(args, "name") == agent \
                and re.search(r'(?<![\\\w-]):loop "', args):
            loop_checks.append(i)
    fails = 0
    if not created:
        print(f"FAIL no tool$create of a tool of {agent}'s own in the log")
        return 1
    for name, c in sorted(created.items(), key=lambda kv: kv[1]):
        check = next((j for j in loop_checks if j > c), None)
        tries = [t for t in tested.get(name, []) if t > c and (check is None or t < check)]
        if tries:
            print(f"ok   {name} tried with tool$test {len(tries)}x after it was written, before its loop was checked")
        else:
            late = [t for t in tested.get(name, []) if t > c]
            why = "only after its loop was checked" if late else "never after it was written"
            print(f"FAIL {name} tried with tool$test {why}")
            fails += 1
    return fails


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print("tool-order.py EVENTS-LOG AGENT")
        sys.exit(1)
    sys.exit(main(sys.argv[1], sys.argv[2]))
