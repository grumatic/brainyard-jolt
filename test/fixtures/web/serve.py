#!/usr/bin/env python3
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# A web server for web-test: listens on a free port of 127.0.0.1, writes the
# port to the file named by its argument, and answers a few fixed routes —
# a page, a long one, a redirect, a 404, an image and a stand-in for
# Tavily's /search.
import json, sys
from http.server import BaseHTTPRequestHandler, HTTPServer

PNG = bytes.fromhex("89504e470d0a1a0a0000000d4948445200000001000000010806000000"
                    "1f15c4890000000d49444154789c6360f80f0000010101005d0bc5d50000000049454e44ae426082")

class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, ctype, body, extra=None):
        data = body if isinstance(body, bytes) else body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/page":
            self.send(200, "text/html; charset=utf-8", "<html><body><p>héllo, wörld</p></body></html>")
        elif self.path == "/long":
            self.send(200, "text/plain", "a" * 5000)
        elif self.path == "/moved":
            self.send(302, "text/plain", "", {"Location": "/page"})
        elif self.path == "/image.png":
            self.send(200, "image/png", PNG)
        else:
            self.send(404, "text/plain", "nope")

    def do_POST(self):
        n = int(self.headers.get("Content-Length", "0"))
        req = json.loads(self.rfile.read(n) or b"{}")
        if self.path != "/search":
            self.send(404, "text/plain", "nope")
        elif req.get("api_key") != "k":
            self.send(401, "application/json", json.dumps({"detail": {"error": "bad key"}}))
        else:
            self.send(200, "application/json", json.dumps({
                "query": req["query"],
                "answer": "an answer" if req.get("include_answer") else None,
                "results": [{"title": "T%d" % i, "url": "https://x/%d" % i, "content": "c", "score": 1}
                            for i in range(req.get("max_results", 5))]}))

srv = HTTPServer(("127.0.0.1", 0), H)
with open(sys.argv[1], "w") as f:
    f.write(str(srv.server_address[1]))
srv.serve_forever()
