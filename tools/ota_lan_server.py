"""Local Windows LAN server for instant OTA UI updates without rebuilding APK.

Usage:
    python tools/ota_lan_server.py [--version 2.0.1] [--port 8088] [--notes "Update UI"]
"""
from __future__ import annotations

import argparse
import hashlib
import http.server
import io
import json
import socket
import zipfile
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
UI_DIR = ROOT_DIR / "app" / "src" / "main" / "assets" / "ui"


def build_ui_bundle(ui_dir: Path) -> tuple[bytes, str]:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for file_path in sorted(ui_dir.rglob("*")):
            if file_path.is_file():
                rel = file_path.relative_to(ui_dir).as_posix()
                zf.write(file_path, arcname=rel)
    data = buf.getvalue()
    digest = hashlib.sha256(data).hexdigest()
    return data, digest


def detect_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"


def create_handler(version: str, notes: str):
    class OtaHandler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            bundle_bytes, sha = build_ui_bundle(UI_DIR)
            if self.path in ("/", "/manifest.json"):
                manifest = json.dumps(
                    {
                        "version": version,
                        "bundleUrl": "ui-bundle.zip",
                        "sha256": sha,
                        "notes": notes,
                    },
                    ensure_ascii=False,
                    indent=2,
                ).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(manifest)))
                self.end_headers()
                self.wfile.write(manifest)
            elif self.path == "/ui-bundle.zip":
                self.send_response(200)
                self.send_header("Content-Type", "application/zip")
                self.send_header("Content-Length", str(len(bundle_bytes)))
                self.end_headers()
                self.wfile.write(bundle_bytes)
            else:
                self.send_error(404)

    return OtaHandler


def main() -> None:
    parser = argparse.ArgumentParser(description="Serve app/src/main/assets/ui over LAN for OTA updates.")
    parser.add_argument("--version", default="2.0.1-lan")
    parser.add_argument("--port", type=int, default=8088)
    parser.add_argument("--notes", default="LAN Dev UI Update")
    args = parser.parse_args()

    lan_ip = detect_lan_ip()
    print(f"[YT Offline OTA] UI Source: {UI_DIR}")
    print(f"[YT Offline OTA] Nhập URL này vào app trên điện thoại: http://{lan_ip}:{args.port}")
    server = http.server.ThreadingHTTPServer(("0.0.0.0", args.port), create_handler(args.version, args.notes))
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[YT Offline OTA] Đã dừng server.")


if __name__ == "__main__":
    main()
