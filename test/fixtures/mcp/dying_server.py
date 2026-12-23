#!/usr/bin/env python3
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

"""Completes the handshake, complains on stderr, and exits — a server whose
command is wrong, which is the common way one dies (a missing token, a bad path).

It waits for the client's `notifications/initialized` before it dies: that is
what says the client has read the reply, so the death is always after the
handshake, however busy the machine (byj-i8u4)."""
import sys, json
req = json.loads(sys.stdin.readline())
sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": req.get("id"),
                             "result": {"protocolVersion": "2024-11-05", "capabilities": {},
                                        "serverInfo": {"name": "dying"}}}) + "\n")
sys.stdout.flush()
sys.stdin.readline()
sys.stderr.write("FATAL: missing API key MYSERVICE_TOKEN\n")
sys.stderr.flush()
sys.exit(1)
