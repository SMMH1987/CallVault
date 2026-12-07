#!/usr/bin/env python3
"""A tiny stand-in for the Hamdabir hub's call/recording API, for scripts/emulator-watched-folders.sh.
Same duplicate rule as the real hub: one stored recording per file content (SHA-256).
argv: port, then SHA-256 values the "company already has" (as if sent from another phone).
/_state shows what the phone sent. Test data only; listens on 127.0.0.1 (10.0.2.2 in the emulator)."""
import hashlib
import json
import sys
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlparse

PRE_KNOWN = set(sys.argv[2:])
STATE = {"calls": {}, "uploads": [], "duplicates": [], "known_asks": 0, "known_asked": []}
STORED = {h: "other-phone-call" for h in PRE_KNOWN}  # sha256 -> call id


class H(BaseHTTPRequestHandler):
    def _send(self, obj, code=200):
        b = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def do_GET(self):
        if self.path == "/_state":
            return self._send(STATE)
        if self.path.startswith("/v1/device/setup"):
            return self._send({"import_network": "any", "import_scan_hours": 6})
        self._send({"detail": "not found"}, 404)

    def do_POST(self):
        body = json.loads(self._body() or b"{}")
        if self.path.startswith("/v1/recordings/known"):
            STATE["known_asks"] += 1
            STATE["known_asked"] += body.get("sha256", [])
            return self._send({"known": {h: STORED[h] for h in body.get("sha256", []) if h in STORED}})
        if self.path.startswith("/v1/calls"):
            out = []
            for c in body.get("calls", []):
                d = c["device_call_id"]
                cid = STATE["calls"].setdefault(d, {"id": str(uuid.uuid4()), **c})["id"]
                out.append({"device_call_id": d, "id": cid, "created": True, "personal": False})
            return self._send({"calls": out})
        self._send({"detail": "not found"}, 404)

    def do_PUT(self):
        u = urlparse(self.path)
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        data = self._body()
        digest = hashlib.sha256(data).hexdigest()
        call = u.path.split("/")[3]
        if q.get("sha256") and q["sha256"] != digest:
            return self._send({"detail": "sha256 mismatch"}, 422)
        if digest in STORED:
            STATE["duplicates"].append({"call": call, "filename": q.get("filename")})
            return self._send({"status": "duplicate", "sha256": digest, "call": STORED[digest]})
        STORED[digest] = call
        STATE["uploads"].append({"call": call, "filename": q.get("filename"), "source": q.get("source"),
                                 "sha256": digest, "size": len(data)})
        return self._send({"status": "stored", "sha256": digest, "size": len(data)}, 201)

    def log_message(self, *a):
        pass


HTTPServer(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 8766), H).serve_forever()
