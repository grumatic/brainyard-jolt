#!/usr/bin/env python3
# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT

# Bedrock's runtime for bedrock-stream-test: listens on a free port of
# 127.0.0.1, writes the port to the file named by its first argument, and
# answers invoke-with-response-stream and converse-stream with AWS's binary
# event stream, a pause after the first delta. Every request's SigV4
# signature is checked here, independently of byj's, against the secret
# named by the second argument: a mismatch is the 403 Bedrock gives. A model
# whose id holds "busy" is refused with a 429; "throttled" fails mid-stream
# with an exception message. The last request's headers and body are
# answered at GET /last.
import base64, binascii, hashlib, hmac, json, sys, time
from urllib.parse import quote, unquote
from http.server import BaseHTTPRequestHandler, HTTPServer

LAST = {}
SECRET = sys.argv[2]

def message(headers, payload):
    hs = b""
    for k, v in headers.items():
        kb, vb = k.encode(), v.encode()
        hs += bytes([len(kb)]) + kb + bytes([7]) + len(vb).to_bytes(2, "big") + vb
    total = 16 + len(hs) + len(payload)
    prelude = total.to_bytes(4, "big") + len(hs).to_bytes(4, "big")
    prelude += binascii.crc32(prelude).to_bytes(4, "big")
    body = prelude + hs + payload
    return body + binascii.crc32(body).to_bytes(4, "big")

def event(kind, obj):
    return message({":event-type": kind, ":content-type": "application/json", ":message-type": "event"},
                   json.dumps(obj).encode())

def chunk(obj):
    return event("chunk", {"bytes": base64.b64encode(json.dumps(obj).encode()).decode()})

def signature_ok(handler, body):
    auth = handler.headers.get("Authorization", "")
    try:
        cred = auth.split("Credential=")[1].split(",")[0]
        signed = auth.split("SignedHeaders=")[1].split(",")[0]
        sig = auth.split("Signature=")[1].strip()
    except IndexError:
        return False
    _, date, region, service, _ = cred.split("/")
    hdrs = {k.lower(): " ".join(v.strip().split()) for k, v in handler.headers.items()}
    path = "/".join(quote(seg, safe="-_.~") for seg in handler.path.split("/"))
    canonical = "\n".join(["POST", path, "", "".join("%s:%s\n" % (h, hdrs.get(h, "")) for h in signed.split(";")),
                           signed, hashlib.sha256(body).hexdigest()])
    scope = "/".join([date, region, service, "aws4_request"])
    to_sign = "\n".join(["AWS4-HMAC-SHA256", hdrs.get("x-amz-date", ""), scope, hashlib.sha256(canonical.encode()).hexdigest()])
    k = ("AWS4" + SECRET).encode()
    for part in [date, region, service, "aws4_request"]:
        k = hmac.new(k, part.encode(), hashlib.sha256).digest()
    return hmac.compare_digest(hmac.new(k, to_sign.encode(), hashlib.sha256).hexdigest(), sig)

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

    def stream(self, items):
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.amazon.eventstream")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()
        for frame, pause in items:
            self.wfile.write(b"%x\r\n%s\r\n" % (len(frame), frame))
            self.wfile.flush()
            time.sleep(pause)
        self.wfile.write(b"0\r\n\r\n")

    def do_GET(self):
        if self.path == "/last":
            self.whole(200, LAST)
        else:
            self.whole(404, {"message": "nope"})

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        LAST.clear()
        LAST.update({"headers": {k.lower(): v for k, v in self.headers.items()}, "body": json.loads(raw or b"{}"),
                     "path": self.path})
        if not signature_ok(self, raw):
            return self.whole(403, {"message": "The request signature we calculated does not match the signature you provided."},
                              {"x-amzn-ErrorType": "InvalidSignatureException"})
        _, _, model, op = self.path.split("/")
        model = unquote(model)
        if "busy" in model:
            return self.whole(429, {"message": "Too many requests, please wait before trying again."},
                              {"x-amzn-ErrorType": "ThrottlingException"})
        if op == "converse-stream":
            return self.stream([(event("messageStart", {"role": "assistant"}), 0),
                                (event("contentBlockDelta", {"contentBlockIndex": 0, "delta": {"text": "Hel"}}), 0.4),
                                (event("contentBlockDelta", {"contentBlockIndex": 0, "delta": {"text": "lo, wörld"}}), 0),
                                (event("messageStop", {"stopReason": "end_turn"}), 0),
                                (event("metadata", {"usage": {"inputTokens": 9, "outputTokens": 4, "totalTokens": 13}}), 0)])
        if "nova" in model:
            return self.stream([(chunk({"messageStart": {"role": "assistant"}}), 0),
                                (chunk({"contentBlockDelta": {"delta": {"text": "Hel"}, "contentBlockIndex": 0}}), 0.4),
                                (chunk({"contentBlockDelta": {"delta": {"text": "lo, wörld"}, "contentBlockIndex": 0}}), 0),
                                (chunk({"messageStop": {"stopReason": "end_turn"}}), 0),
                                (chunk({"metadata": {"usage": {"inputTokens": 3, "outputTokens": 4, "cacheReadInputTokenCount": 6}}}), 0)])
        items = [(chunk({"type": "message_start", "message": {"usage": {"input_tokens": 3, "cache_read_input_tokens": 7, "output_tokens": 1}}}), 0),
                 (chunk({"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "Hel"}}), 0.4)]
        if "throttled" in model:
            items.append((message({":message-type": "exception", ":exception-type": "throttlingException",
                                   ":content-type": "application/json"},
                                  json.dumps({"message": "Too many tokens, please wait before trying again."}).encode()), 0))
        else:
            items += [(chunk({"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "lo, wörld"}}), 0),
                      (chunk({"type": "message_delta", "delta": {"stop_reason": "end_turn"}, "usage": {"output_tokens": 4}}), 0),
                      (chunk({"type": "message_stop"}), 0)]
        self.stream(items)

srv = HTTPServer(("127.0.0.1", 0), H)
with open(sys.argv[1], "w") as f:
    f.write(str(srv.server_address[1]))
srv.serve_forever()
