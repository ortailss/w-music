#!/usr/bin/env python3
"""
W-music Dev & Log Collector Server.
Serves W-music.apk + iphone-install.py over LAN/Tailscale and receives auto-uploaded watch logs.
"""
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APK_PATH = os.path.join(ROOT, "W-music.apk")
INSTALLER_PATH = os.path.join(ROOT, "iphone-install.py")
LOG_DIR = os.path.join(ROOT, "logs")
os.makedirs(LOG_DIR, exist_ok=True)

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8765


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        ts = datetime.now().strftime("%H:%M:%S")
        sys.stdout.write(f"[{ts}] {self.client_address[0]} {fmt % args}\n")
        sys.stdout.flush()

    def _send_file(self, path: str, content_type: str):
        if not os.path.isfile(path):
            self.send_error(404, "File not found")
            return
        size = os.path.getsize(path)
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(size))
        self.end_headers()
        with open(path, "rb") as f:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/W-music.apk":
            self._send_file(APK_PATH, "application/vnd.android.package-archive")
        elif path == "/iphone-install.py":
            self._send_file(INSTALLER_PATH, "text/x-python; charset=utf-8")
        elif path in ("/site", "/site/"):
            self._send_file(os.path.join(ROOT, "docs", "index.html"), "text/html; charset=utf-8")
        elif path == "/site/icon.png":
            self._send_file(os.path.join(ROOT, "docs", "icon.png"), "image/png")
        elif path == "/site/install.ps1":
            self._send_file(os.path.join(ROOT, "docs", "install.ps1"), "text/plain; charset=utf-8")
        elif path == "/site/install.sh":
            self._send_file(os.path.join(ROOT, "docs", "install.sh"), "text/x-shellscript; charset=utf-8")
        elif path == "/site/iphone-install.py":
            self._send_file(os.path.join(ROOT, "docs", "iphone-install.py"), "text/x-python; charset=utf-8")
        elif path in ("/", "/health"):
            body = b"W-music dev server OK\n"
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        elif path == "/logs":
            latest = os.path.join(LOG_DIR, "latest.log")
            if os.path.isfile(latest):
                self._send_file(latest, "text/plain; charset=utf-8")
            else:
                body = b"(no logs uploaded yet)\n"
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
        else:
            self.send_error(404, "Not Found")

    def do_POST(self):
        path = self.path.split("?", 1)[0]
        if path != "/api/logs":
            self.send_error(404, "Not Found")
            return
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0 or length > 2 * 1024 * 1024:
            self.send_error(400, "Invalid log payload size")
            return
        data = self.rfile.read(length)
        dev_id = re.sub(r"[^A-Za-z0-9_.-]", "_", self.headers.get("X-Device-Id", "watch"))[:32]
        model = self.headers.get("X-Device-Model", "unknown")[:64]
        header = (
            f"=== UPLOAD {datetime.now().isoformat(timespec='seconds')} "
            f"from={self.client_address[0]} dev={dev_id} model={model} bytes={len(data)} ===\n"
        ).encode("utf-8")

        dev_file = os.path.join(LOG_DIR, f"watch-{dev_id}.log")
        latest_file = os.path.join(LOG_DIR, "latest.log")
        for target in (dev_file, latest_file):
            with open(target, "wb") as f:
                f.write(header)
                f.write(data)

        resp = b"OK\n"
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(resp)))
        self.end_headers()
        self.wfile.write(resp)


if __name__ == "__main__":
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print(f"W-music dev server listening on 0.0.0.0:{PORT}")
    print(f"  APK:       http://<your-lan-ip>:{PORT}/W-music.apk")
    print(f"  Installer: http://<your-lan-ip>:{PORT}/iphone-install.py")
    print(f"  Site:      http://<your-lan-ip>:{PORT}/site/")
    print(f"  Logs POST: http://<your-lan-ip>:{PORT}/api/logs -> {LOG_DIR}/latest.log")
    sys.stdout.flush()
    srv.serve_forever()
