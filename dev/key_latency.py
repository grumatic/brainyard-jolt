#!/usr/bin/env python3
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT
"""How long a key takes to reach the screen, measured from outside.

byj runs under a pseudo-terminal exactly as a person's terminal runs it; a key
is written to the pty, and two times are read back from what the terminal is
sent: the FIRST byte (the screen began to answer) and the LAST byte before the
output goes quiet (the frame is done). Nothing inside byj is asked, so the
numbers include everything a person waits for — ncurses' own wait after an
Escape, the loop's poll, the handler, the layout and the paint.

    dev/key_latency.py                        # target/byj, every scenario and burst
    dev/key_latency.py --binary byj --trials 9  # the installed one, to compare
    dev/key_latency.py --only esc-search,type
    dev/key_latency.py --turns 40             # a full transcript under the keys
    dev/key_latency.py --project ~/some/repo --only left-list,hold-down-list
    ESCDELAY=25 dev/key_latency.py            # a person's own ESCDELAY, which byj leaves alone

It runs the mock provider in a temporary project, with a projects home of its
own (BY_PROJECTS_HOME, as dev/own-homes.sh does), so nothing is spent and the
person's stores are not touched. `--project` runs it in a real directory
instead, for the Claude Code and Codex sessions the session list reads there,
and asks no question in it, so no turn is kept in its git refs (RFC-069). The
first run after a build pays macOS's scan of the new binary. RFC-028 "Key
latency" quotes what it measured.
"""

import argparse
import fcntl
import os
import pty
import select
import shutil
import signal
import statistics
import struct
import sys
import tempfile
import termios
import time

ESC = b"\x1b"
# what a terminal sends for the arrows once ncurses has put it in keypad
# transmit mode (smkx), as it does at start: terminfo's kcub1, kcuu1, kcud1 —
# `ESC [ D` is then not a key ncurses knows, and reads as alt+[ and a D
LEFT = b"\x1bOD"
UP = b"\x1bOA"
DOWN = b"\x1bOB"
CTRL_F = b"\x06"
CTRL_G = b"\x07"
CTRL_Q = b"\x11"
BACKSPACE = b"\x7f"


def spawn(argv, cols, rows, env, cwd):
    pid, fd = pty.fork()
    if pid == 0:
        try:
            fcntl.ioctl(0, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
            os.chdir(cwd)
            os.execvpe(argv[0], argv, env)
        finally:
            os._exit(127)
    return pid, fd


class Pty:
    def __init__(self, fd):
        self.fd = fd
        self.log = bytearray()

    def drain(self, quiet_ms, max_ms, await_first=False):
        """Read until nothing arrives for `quiet_ms`; returns (first, last, n)
        as perf_counter seconds of the first and last chunk (None when none).
        `await_first` waits up to `max_ms` for the first byte (a key's answer)
        rather than taking `quiet_ms` of silence from the start as settled."""
        first = last = None
        n = 0
        start = time.perf_counter()
        while True:
            now = time.perf_counter()
            if (now - start) * 1000 > max_ms:
                break
            ref = last if last is not None else start
            wait = quiet_ms / 1000 - (now - ref)
            if last is None and await_first:
                wait = max_ms / 1000 - (now - start)
            if wait <= 0:
                break
            r, _, _ = select.select([self.fd], [], [], wait)
            if not r:
                break
            try:
                chunk = os.read(self.fd, 65536)
            except OSError:
                break
            if not chunk:
                break
            t = time.perf_counter()
            if first is None:
                first = t
            last = t
            n += len(chunk)
            self.log += chunk
        return first, last, n

    def settle(self, quiet_ms=400, max_ms=20000):
        """Wait for the screen to stop changing."""
        return self.drain(quiet_ms, max_ms)

    def key(self, data, quiet_ms, max_ms):
        """Write `data` and time the answer: (first-byte ms, last-byte ms, bytes)."""
        t0 = time.perf_counter()
        os.write(self.fd, data)
        first, last, n = self.drain(quiet_ms, max_ms, await_first=True)
        if first is None:
            return None, None, 0
        return (first - t0) * 1000, (last - t0) * 1000, n


# A scenario is (name, setup, measured key, undo). Setup and undo are lists of
# keys, each sent and settled on its own outside the timing — an Escape with
# another key right behind it is an alt chord, not two keys. The measured key
# is what is timed.
SCENARIOS = [
    ("type", [], b"a", [BACKSPACE]),
    ("backspace", [b"a"], BACKSPACE, []),
    ("ctrl-f-open", [], CTRL_F, [ESC]),
    ("esc-search", [CTRL_F], ESC, []),
    ("slash-menu", [], b"/", [ESC, BACKSPACE]),
    ("esc-menu", [b"/"], ESC, [BACKSPACE]),
    ("left-list", [], LEFT, [ESC]),
    ("esc-list", [LEFT], ESC, []),
    ("up-history", [], UP, [DOWN]),
    # ctrl+g in the list: what the marked session changed, which is git run
    # several times (once, in a directory that is not a repository)
    ("ctrl-g-list", [LEFT], CTRL_G, [ESC]),
    # a task typed into the list starts a session beside it: what a session
    # costs to start, on the loop thread, before the list can answer
    ("list-task", [LEFT, b"t", b"a", b"s", b"k"], b"\r", [ESC]),
]


# A burst is a key held down: (name, setup, key, count, undo). The keys go out
# `--burst-gap` ms apart, as a terminal's auto-repeat sends them, and what is
# timed is how long the screen takes to catch up after the LAST one — a loop
# that paints once per key falls behind keys that come faster than its frames.
BURSTS = [
    ("hold-a", [], b"a", 30, [b"\x15"]),            # ctrl+u clears the line
    ("hold-down-list", [LEFT], DOWN, 20, [ESC]),
]


def burst(p, key, count, gap_ms, quiet_ms, max_ms):
    """Send `key` `count` times `gap_ms` apart; the ms from the last write to
    the last byte of the answer (0 when nothing more came)."""
    for i in range(count):
        t = time.perf_counter()
        os.write(p.fd, key)
        if i < count - 1:
            # read what comes while waiting, so the pty never fills
            p.drain(gap_ms, gap_ms)
            left = gap_ms / 1000 - (time.perf_counter() - t)
            if left > 0:
                time.sleep(left)
    t_last = time.perf_counter()
    first, last, n = p.drain(quiet_ms, max_ms)
    return (last - t_last) * 1000 if last is not None else 0.0


def send(p, key, args):
    """Send `key` outside the timing and wait for the screen to settle: an
    Escape may be answered only after ncurses' own wait, and a key sent inside
    that wait becomes half an alt chord, so its settle is longer."""
    os.write(p.fd, key)
    p.settle(quiet_ms=args.escape_settle if key == ESC else args.quiet)


def stop(pid, p):
    """ctrl+q, and the process killed if it has not gone in 3 s."""
    try:
        os.write(p.fd, CTRL_Q)
    except OSError:
        pass
    deadline = time.time() + 3
    while time.time() < deadline:
        try:
            if os.waitpid(pid, os.WNOHANG)[0]:
                return
        except ChildProcessError:
            return
        p.drain(100, 100)
    os.kill(pid, signal.SIGKILL)
    os.waitpid(pid, 0)


def run(args):
    # absolute: the child runs in the temporary project
    binary = os.path.abspath(shutil.which(args.binary) or args.binary)
    work = tempfile.mkdtemp(prefix="byj-latency.")
    project = os.path.abspath(args.project) if args.project else os.path.join(work, "project")
    home = os.path.join(work, "home")
    tmp = os.path.join(work, "tmp")
    for d in ([] if args.project else [project]) + [home, tmp]:
        os.makedirs(d)
    env = dict(os.environ)
    env.update({"TERM": args.term, "BY_PROJECTS_HOME": home, "TMPDIR": tmp,
                "COLUMNS": str(args.cols), "LINES": str(args.rows)})
    argv = [binary, "run", "-p", "mock"] + args.extra
    pid, fd = spawn(argv, args.cols, args.rows, env, project)
    p = Pty(fd)
    try:
        t0 = time.perf_counter()
        first, last, _ = p.drain(1500, 30000, await_first=True)
        if first is None:
            print("byj wrote nothing in 30 s", file=sys.stderr)
            return 1
        print(f"# started: first output {1000 * (first - t0):.0f} ms, quiet after {1000 * (last - t0):.0f} ms")
        # questions first, so there is a transcript, an Up-history and a
        # session in the list
        for i in range(args.turns):
            os.write(fd, f"question {i + 1}: read the notes and say what they hold".encode())
            p.settle(quiet_ms=300)
            # a return right behind typed text is taken for a pasted line
            # break (RFC-028 "A paste and a person"), so it waits
            time.sleep(0.1)
            os.write(fd, b"\r")
            p.settle(quiet_ms=1000 if args.turns > 1 else 1500, max_ms=30000)
        if args.turns:
            print(f"# {args.turns} turn(s) in the transcript")
        only = set(args.only.split(",")) if args.only else None
        for name, setup, measured, undo in SCENARIOS:
            if only and name not in only:
                continue
            firsts, quiets = [], []
            for _ in range(args.trials):
                for k in setup:
                    send(p, k, args)
                p.settle(quiet_ms=args.quiet)
                f, q, n = p.key(measured, args.quiet, args.max_ms)
                if f is not None:
                    firsts.append(f)
                    quiets.append(q)
                for k in undo:
                    send(p, k, args)
            if firsts:
                print(f"{name:14s} first byte  median {statistics.median(firsts):7.1f} ms"
                      f"  min {min(firsts):7.1f}  max {max(firsts):7.1f}"
                      f"   | last byte median {statistics.median(quiets):7.1f} ms   (n={len(firsts)}/{args.trials})")
            else:
                print(f"{name:14s} no answer within {args.max_ms} ms")
            sys.stdout.flush()
        for name, setup, key, count, undo in BURSTS:
            if only and name not in only:
                continue
            lags = []
            for _ in range(args.trials):
                for k in setup:
                    send(p, k, args)
                p.settle(quiet_ms=args.quiet)
                lags.append(burst(p, key, count, args.burst_gap, args.quiet, args.max_ms))
                for k in undo:
                    send(p, k, args)
            print(f"{name:14s} {count} keys {args.burst_gap} ms apart: the screen caught up "
                  f"median {statistics.median(lags):7.1f} ms after the last  "
                  f"(min {min(lags):.1f}, max {max(lags):.1f}, n={len(lags)})")
            sys.stdout.flush()
    finally:
        stop(pid, p)
        if args.keep_log:
            with open(args.keep_log, "wb") as f:
                f.write(bytes(p.log))
        shutil.rmtree(work, ignore_errors=True)
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--binary", default="target/byj")
    ap.add_argument("--cols", type=int, default=120)
    ap.add_argument("--rows", type=int, default=40)
    ap.add_argument("--term", default=os.environ.get("TERM", "xterm-256color"))
    ap.add_argument("--trials", type=int, default=7)
    ap.add_argument("--quiet", type=int, default=250,
                    help="ms of silence that ends a frame (default 250)")
    ap.add_argument("--max-ms", type=int, default=5000)
    ap.add_argument("--escape-settle", type=int, default=1500,
                    help="ms of silence after a setup or undo that holds an Escape (default 1500)")
    ap.add_argument("--only", default=None, help="comma-separated scenario names")
    ap.add_argument("--burst-gap", type=int, default=33,
                    help="ms between the keys of a held-down burst (default 33, a 30 Hz auto-repeat)")
    ap.add_argument("--turns", type=int, default=None,
                    help="questions asked before measuring, so there is a transcript (default 1, "
                         "0 with --project; 0 is an empty session)")
    ap.add_argument("--keep-log", default=None, help="write what the terminal was sent here")
    ap.add_argument("--project", default=None,
                    help="run byj in this directory instead of an empty one — its Claude Code and "
                         "Codex sessions are what the session list reads; with --turns 0, so no turn "
                         "is kept in its git refs")
    ap.add_argument("extra", nargs="*", help="more arguments for byj run")
    args = ap.parse_args()
    if args.project and args.turns:
        ap.error("--project asks no question: a turn there would be kept in its git refs")
    if args.turns is None:
        args.turns = 0 if args.project else 1
    sys.exit(run(args))


if __name__ == "__main__":
    main()
