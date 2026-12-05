#!/usr/bin/env python3
"""A tiny stand-in for the Hamdabir hub's SIM-gateway API, for scripts/emulator-sms-two.sh.
Serves /v1/sms/config, /outbox (one message to the second emulator), /status, /inbound, and
/_state (what the phone reported). Test data only; listens on 127.0.0.1 (the emulator sees it as 10.0.2.2)."""
import json
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

TO = sys.argv[2] if len(sys.argv) > 2 else "5556"
STATE = {"status": [], "inbound": [], "leased": 0, "config_reads": 0}
CONFIG = {"enabled": True, "dry_run": False, "test_phones": [], "daily_cap": 40, "min_gap_seconds": 20,
          "inbound_senders": ["BankTest"], "default_sim_slot": None, "customer_sms": True,
          "customer_sms_slots": [0], "private_numbers": ["09129998888"]}
# two addressing forms for the same phone B, to see which one the emulator radio routes
MSGS = [{"id": "e2e-1", "to": TO, "text": "Hamdabir two-emulator test 1", "sim_slot": None, "kind": "transactional"},
        {"id": "e2e-2", "to": "1555521" + TO[-4:], "text": "Hamdabir two-emulator test 2", "sim_slot": None,
         "kind": "transactional"}]


class H(BaseHTTPRequestHandler):
    def _send(self, obj, code=200):
        b = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        if self.path.startswith("/v1/sms/config"):
            STATE["config_reads"] += 1
            return self._send(CONFIG)
        if self.path.startswith("/v1/sms/outbox"):
            seen = {s.get("id") for s in STATE["status"]}
            todo = [m for m in MSGS if m["id"] not in seen]
            STATE["leased"] += len(todo)
            return self._send({"messages": todo[:1]})
        if self.path == "/_state":
            return self._send(STATE)
        self._send({"detail": "not found"}, 404)

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = json.loads(self.rfile.read(n) or b"{}")
        if self.path.startswith("/v1/sms/status"):
            STATE["status"] += body.get("items", [])
            return self._send({"changed": len(body.get("items", []))})
        if self.path.startswith("/v1/sms/inbound"):
            STATE["inbound"] += body.get("messages", [])
            return self._send({"stored": len(body.get("messages", []))})
        self._send({"detail": "not found"}, 404)

    def log_message(self, *a):
        pass


HTTPServer(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 8765), H).serve_forever()
