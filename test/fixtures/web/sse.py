#!/usr/bin/env python3
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# A provider for http-stream-test: listens on a free port of 127.0.0.1,
# writes the port to the file named by its argument, and answers Anthropic's
# /v1/messages and OpenAI's /v1/chat/completions — streamed as server-sent
# events with a pause between deltas when the body asks for a stream, whole
# otherwise. A model named "busy" is refused with a 429 and a Retry-After, and
# "overloaded" fails mid-stream with Anthropic's error event. The last
# request's headers and body are answered at GET /last.
import json, sys, time
from http.server import BaseHTTPRequestHandler, HTTPServer

LAST = {}

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def whole(self, code, obj, extra=None):
        data = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def events(self, items):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()
        for name, obj, pause in items:
            frame = ("event: %s\n" % name if name else "") + "data: %s\n\n" % (obj if isinstance(obj, str) else json.dumps(obj))
            b = frame.encode()
            self.wfile.write(b"%x\r\n%s\r\n" % (len(b), b))
            self.wfile.flush()
            time.sleep(pause)
        self.wfile.write(b"0\r\n\r\n")

    def do_GET(self):
        if self.path == "/last":
            self.whole(200, LAST)
        else:
            self.whole(404, {"error": {"message": "nope"}})

    def do_POST(self):
        n = int(self.headers.get("Content-Length", "0"))
        req = json.loads(self.rfile.read(n) or b"{}")
        LAST.clear()
        LAST.update({"headers": {k.lower(): v for k, v in self.headers.items()}, "body": req})
        model = req.get("model")
        if model == "busy":
            return self.whole(429, {"error": {"type": "rate_limit_error", "message": "slow down"}}, {"Retry-After": "2"})
        if self.path == "/v1/messages":
            if not req.get("stream"):
                return self.whole(200, {"content": [{"type": "text", "text": "whole reply"}],
                                        "usage": {"input_tokens": 5, "output_tokens": 2}})
            items = [("message_start", {"type": "message_start", "message": {"usage": {"input_tokens": 3, "cache_read_input_tokens": 7, "output_tokens": 1}}}, 0),
                     ("content_block_start", {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}}, 0),
                     ("content_block_delta", {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "Hel"}}, 0.4)]
            if model == "overloaded":
                items.append(("error", {"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}}, 0))
            else:
                items += [("content_block_delta", {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "lo, wörld"}}, 0),
                          ("message_delta", {"type": "message_delta", "delta": {"stop_reason": "end_turn"}, "usage": {"output_tokens": 4}}, 0),
                          ("message_stop", {"type": "message_stop"}, 0)]
            return self.events(items)
        if self.path == "/v1/chat/completions":
            if not req.get("stream"):
                return self.whole(200, {"choices": [{"message": {"content": "whole reply"}}],
                                        "usage": {"prompt_tokens": 5, "completion_tokens": 2}})
            items = [(None, {"choices": [{"delta": {"role": "assistant", "content": "Hel"}}]}, 0.4),
                     (None, {"choices": [{"delta": {"content": "lo, wörld"}}]}, 0),
                     (None, {"choices": [{"delta": {}, "finish_reason": "stop"}]}, 0)]
            if (req.get("stream_options") or {}).get("include_usage"):
                items.append((None, {"choices": [], "usage": {"prompt_tokens": 9, "completion_tokens": 4}}, 0))
            items.append((None, "[DONE]", 0))
            return self.events(items)
        self.whole(404, {"error": {"message": "nope"}})

srv = HTTPServer(("127.0.0.1", 0), H)
with open(sys.argv[1], "w") as f:
    f.write(str(srv.server_address[1]))
srv.serve_forever()
