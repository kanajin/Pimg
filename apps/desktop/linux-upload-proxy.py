"""Loopback-only HTTPS fixture: hold a committed first-chunk response.

Run only in the disposable Linux test VM, using its synthetic certificate.
No credentials, bodies or request headers are logged.
"""
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import ssl
import sys
import threading
import time


control = Path(sys.argv[3])
control.mkdir(exist_ok=True)
lock = threading.Lock()
used = set()
hop = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
       "te", "trailer", "transfer-encoding", "upgrade"}


def record(event):
    with lock:
        with (control / "events.jsonl").open("a") as log:
            log.write(json.dumps({"time": time.monotonic(), **event}) + "\n")


class Proxy(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def forward(self):
        length = int(self.headers.get("Content-Length", "0"))
        if not 0 <= length <= 4 * 1024 * 1024:
            self.send_error(413)
            return
        data = self.rfile.read(length)
        if len(data) != length:
            return
        headers = {key: value for key, value in self.headers.items() if key.lower() not in hop}
        upstream = http.client.HTTPConnection("127.0.0.1", 4317, timeout=30)
        try:
            upstream.request(self.command, self.path, data if length else None, headers)
            response = upstream.getresponse()
            held = None
            chunk = re.fullmatch(r"/api/uploads/([0-9a-f-]+)\?offset=(\d+)", self.path)
            if self.command == "PUT" and chunk:
                record({"event": "chunk", "id": chunk[1], "offset": int(chunk[2]),
                        "bytes": length, "status": response.status})
                if chunk[2] == "0" and response.status == 200 and (control / "arm.json").exists():
                    token = json.loads((control / "arm.json").read_text())["token"]
                    assert re.fullmatch(r"[a-z-]+", token)
                    with lock:
                        first = token not in used
                        used.add(token)
                    if first:
                        held = response.read()
                        session = json.loads(held)
                        assert session["offset"] == length and session["state"] == "uploading"
                        marker = {"id": session["id"], "offset": session["offset"], "token": token}
                        temp = control / (token + ".tmp")
                        temp.write_text(json.dumps(marker))
                        temp.replace(control / (token + "-held.json"))
                        record({"event": "held", **marker})
                        deadline = time.monotonic() + 120
                        while not (control / (token + "-release")).exists():
                            if time.monotonic() > deadline:
                                raise TimeoutError("Upload gate was not released")
                            time.sleep(0.05)
                        record({"event": "released", **marker})
            self.send_response(response.status)
            for key, value in response.getheaders():
                if key.lower() not in hop:
                    self.send_header(key, value)
            self.send_header("Connection", "close")
            self.end_headers()
            if held is not None:
                self.wfile.write(held)
            else:
                while block := response.read(64 * 1024):
                    self.wfile.write(block)
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError):
            record({"event": "client_disconnected", "method": self.command, "path": self.path})
        finally:
            upstream.close()

    do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = forward


server = ThreadingHTTPServer(("127.0.0.1", 8443), Proxy)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain(sys.argv[1], sys.argv[2])
server.socket = context.wrap_socket(server.socket, server_side=True)
server.serve_forever()
