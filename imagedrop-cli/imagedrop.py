#!/usr/bin/env python3
"""
ImageDrop - Receive images from Android over WiFi

Usage:
    python imagedrop.py [--port PORT]

Run this in the directory where you want to receive files.
The Android app will discover this service automatically.
"""

import argparse
import atexit
import json
import os
import select
import signal
import socket
import sys
import termios
import threading
import tty
from http.server import HTTPServer, BaseHTTPRequestHandler

# Global for terminal restoration
_original_terminal_settings = None


def _restore_terminal():
    """Restore terminal settings - called on exit."""
    global _original_terminal_settings
    if _original_terminal_settings:
        try:
            termios.tcsetattr(sys.stdin, termios.TCSADRAIN, _original_terminal_settings)
        except Exception:
            pass
        _original_terminal_settings = None


def _signal_handler(signum, frame):
    """Handle termination signals."""
    _restore_terminal()
    sys.exit(0)

from zeroconf import ServiceInfo, Zeroconf

SERVICE_TYPE = "_imagedrop._tcp.local."
SERVICE_NAME = "ImageDrop"

# Global state for pending transfers
pending_transfer = {
    "active": False,
    "approved": None,  # None = waiting, True = approved, False = rejected
    "files": [],
    "total_size": 0,
    "lock": threading.Lock(),
    "event": threading.Event(),
}


def get_local_ip():
    """Get the local IP address of this machine, preferring WiFi over VPN."""
    import subprocess

    # Try to get WiFi interface IP first (works on macOS)
    try:
        # Get IP from en0 (typically WiFi on Mac)
        result = subprocess.run(
            ["ipconfig", "getifaddr", "en0"],
            capture_output=True, text=True, timeout=2
        )
        if result.returncode == 0 and result.stdout.strip():
            ip = result.stdout.strip()
            # Verify it's a local network IP (192.168.x.x, 10.x.x.x, 172.16-31.x.x)
            if ip.startswith("192.168.") or ip.startswith("10.") or ip.startswith("172."):
                return ip
    except Exception:
        pass

    # Fallback: try to find any 192.168.x.x address (common home network)
    try:
        result = subprocess.run(
            ["ifconfig"],
            capture_output=True, text=True, timeout=2
        )
        if result.returncode == 0:
            for line in result.stdout.split("\n"):
                if "inet 192.168." in line:
                    parts = line.split()
                    idx = parts.index("inet") + 1
                    return parts[idx]
    except Exception:
        pass

    # Last resort: use the default route method (may return VPN IP)
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def format_size(size):
    """Format file size for display."""
    for unit in ["B", "KB", "MB", "GB"]:
        if size < 1024:
            return f"{size:.1f} {unit}"
        size /= 1024
    return f"{size:.1f} TB"


def parse_multipart(content_type, body):
    """Parse multipart form data without using deprecated cgi module."""
    files = []

    boundary = None
    for part in content_type.split(";"):
        part = part.strip()
        if part.startswith("boundary="):
            boundary = part[9:].strip('"')
            break

    if not boundary:
        return files

    boundary_bytes = f"--{boundary}".encode()
    parts = body.split(boundary_bytes)

    for part in parts:
        if not part or part == b"--\r\n" or part == b"--":
            continue

        part = part.strip()
        if not part or part == b"--":
            continue

        try:
            if b"\r\n\r\n" in part:
                header_data, content = part.split(b"\r\n\r\n", 1)
            elif b"\n\n" in part:
                header_data, content = part.split(b"\n\n", 1)
            else:
                continue

            header_text = header_data.decode("utf-8", errors="replace")
            headers = {}
            for line in header_text.split("\n"):
                line = line.strip()
                if ":" in line:
                    key, value = line.split(":", 1)
                    headers[key.strip().lower()] = value.strip()

            content_disp = headers.get("content-disposition", "")
            if 'filename="' in content_disp:
                start = content_disp.index('filename="') + 10
                end = content_disp.index('"', start)
                filename = content_disp[start:end]

                if content.endswith(b"--"):
                    content = content[:-2]
                content = content.rstrip(b"\r\n")

                files.append({
                    "filename": filename,
                    "content": content,
                    "content_type": headers.get("content-type", "application/octet-stream")
                })
        except Exception:
            continue

    return files


class ImageDropHandler(BaseHTTPRequestHandler):
    """HTTP handler for receiving uploaded files."""

    def log_message(self, format, *args):
        pass  # Suppress default logging

    def do_GET(self):
        """Handle GET requests."""
        if self.path == "/status":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"status": "ready"}).encode())
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        """Handle POST requests."""
        if self.path == "/prepare":
            self._handle_prepare()
        elif self.path == "/upload":
            self._handle_upload()
        else:
            self.send_response(404)
            self.end_headers()

    def _handle_prepare(self):
        """Handle transfer preparation - ask user for confirmation."""
        global pending_transfer

        try:
            content_length = int(self.headers.get("Content-Length", 0))
            body = self.rfile.read(content_length)
            data = json.loads(body.decode("utf-8"))

            file_count = data.get("fileCount", 0)
            total_size = data.get("totalSize", 0)
            file_names = data.get("fileNames", [])

            with pending_transfer["lock"]:
                if pending_transfer["active"]:
                    self.send_response(409)  # Conflict
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(json.dumps({
                        "status": "error",
                        "message": "Another transfer is pending"
                    }).encode())
                    return

                pending_transfer["active"] = True
                pending_transfer["approved"] = None
                pending_transfer["files"] = file_names
                pending_transfer["total_size"] = total_size
                pending_transfer["event"].clear()

            # Show prompt to user
            print(f"\n{'='*50}")
            print(f"  INCOMING TRANSFER REQUEST")
            print(f"{'='*50}")
            print(f"  Files: {file_count}")
            print(f"  Total size: {format_size(total_size)}")
            if file_names:
                print(f"  Names: {', '.join(file_names[:5])}", end="")
                if len(file_names) > 5:
                    print(f" ... and {len(file_names) - 5} more")
                else:
                    print()
            print(f"{'='*50}")

            # Ask for confirmation in a separate thread to not block
            def ask_confirmation():
                global pending_transfer
                approved = False
                try:
                    sys.stdout.write("  Accept transfer? [Y/n]: ")
                    sys.stdout.flush()
                    while True:
                        # Wait for keypress (terminal is already in cbreak mode)
                        if select.select([sys.stdin], [], [], 0.1)[0]:
                            ch = sys.stdin.read(1)
                            if ch.lower() == 'y' or ch in ('\r', '\n'):  # y or Enter
                                approved = True
                                print("Y")
                                break
                            elif ch.lower() == 'n' or ch == '\x1b':  # n or Esc
                                approved = False
                                print("n")
                                break
                        # Check if we should stop
                        if pending_transfer["event"].is_set():
                            return
                except Exception:
                    approved = False

                with pending_transfer["lock"]:
                    pending_transfer["approved"] = approved
                    pending_transfer["event"].set()

                if approved:
                    print("  Waiting for files...\n")
                else:
                    print("  Transfer rejected.\n")

            confirm_thread = threading.Thread(target=ask_confirmation, daemon=True)
            confirm_thread.start()

            # Wait for user response (with timeout)
            pending_transfer["event"].wait(timeout=60)

            with pending_transfer["lock"]:
                approved = pending_transfer["approved"]
                if approved is None:
                    # Timeout
                    pending_transfer["active"] = False
                    print("\n  Transfer request timed out.\n")

            if approved:
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"status": "approved"}).encode())
            else:
                with pending_transfer["lock"]:
                    pending_transfer["active"] = False
                self.send_response(403)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({
                    "status": "rejected",
                    "message": "Transfer rejected by user"
                }).encode())

        except Exception as e:
            with pending_transfer["lock"]:
                pending_transfer["active"] = False
            self.send_response(500)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({
                "status": "error",
                "message": str(e)
            }).encode())

    def _handle_upload(self):
        """Handle file upload."""
        global pending_transfer

        with pending_transfer["lock"]:
            if not pending_transfer["active"] or not pending_transfer["approved"]:
                self.send_response(403)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({
                    "status": "error",
                    "message": "No approved transfer pending"
                }).encode())
                return

        content_type = self.headers.get("Content-Type", "")
        if not content_type.startswith("multipart/form-data"):
            self.send_response(400)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({
                "status": "error",
                "message": "Expected multipart/form-data"
            }).encode())
            return

        try:
            content_length = int(self.headers.get("Content-Length", 0))
            body = self.rfile.read(content_length)
            files = parse_multipart(content_type, body)

            received_files = []

            for file_info in files:
                filename = os.path.basename(file_info["filename"])
                if not filename:
                    continue

                save_path = self._get_unique_filename(filename)
                file_data = file_info["content"]

                with open(save_path, "wb") as f:
                    f.write(file_data)

                mtime_str = self.headers.get("X-File-Mtime")
                if mtime_str:
                    try:
                        mtime_ms = int(mtime_str)
                        mtime_s = mtime_ms / 1000.0
                        os.utime(save_path, (mtime_s, mtime_s))
                    except (ValueError, OSError):
                        pass

                received_files.append(filename)
                file_size = len(file_data)
                print(f"  Received: {filename} ({format_size(file_size)})")

            # Reset pending transfer
            with pending_transfer["lock"]:
                pending_transfer["active"] = False
                pending_transfer["approved"] = None

            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({
                "status": "success",
                "received": len(received_files),
                "files": received_files
            }).encode())

            if received_files:
                print(f"\n  Transfer complete: {len(received_files)} file(s)\n")
                print(f"  Waiting for connections...")
                print(f"  (Press Esc or Ctrl+C to stop)\n")

        except Exception as e:
            with pending_transfer["lock"]:
                pending_transfer["active"] = False
            print(f"  Error receiving files: {e}")
            self.send_response(500)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({
                "status": "error",
                "message": str(e)
            }).encode())

    def _get_unique_filename(self, filename):
        """Get a unique filename to avoid overwriting."""
        if not os.path.exists(filename):
            return filename

        base, ext = os.path.splitext(filename)
        counter = 1
        while True:
            new_name = f"{base}_{counter}{ext}"
            if not os.path.exists(new_name):
                return new_name
            counter += 1


class ImageDropServer:
    """Main server class handling HTTP and mDNS."""

    def __init__(self, port=0):
        self.port = port
        self.httpd = None
        self.zeroconf = None
        self.service_info = None
        self._stop_event = threading.Event()
        self._old_settings = None

    def _key_listener(self):
        """Listen for Esc key press in a separate thread (only when not in transfer prompt)."""
        try:
            while not self._stop_event.is_set():
                # Don't consume keys while a transfer prompt is active
                with pending_transfer["lock"]:
                    if pending_transfer["active"]:
                        pass  # Skip reading, let the prompt handle it
                    else:
                        if select.select([sys.stdin], [], [], 0.1)[0]:
                            ch = sys.stdin.read(1)
                            if ch == '\x1b':  # Esc key
                                self._stop_event.set()
                                if self.httpd:
                                    self.httpd.shutdown()
                                break
                        continue
                # Small sleep when transfer is active to avoid busy loop
                import time
                time.sleep(0.1)
        except Exception:
            pass

    def start(self):
        """Start the server and advertise via mDNS."""
        self.httpd = HTTPServer(("0.0.0.0", self.port), ImageDropHandler)
        self.port = self.httpd.server_address[1]

        local_ip = get_local_ip()

        self.zeroconf = Zeroconf()
        hostname = socket.gethostname()

        self.service_info = ServiceInfo(
            SERVICE_TYPE,
            f"{SERVICE_NAME} ({hostname}).{SERVICE_TYPE}",
            addresses=[socket.inet_aton(local_ip)],
            port=self.port,
            properties={"version": "1", "hostname": hostname},
        )

        self.zeroconf.register_service(self.service_info)

        print(f"\n{'='*50}")
        print(f"  ImageDrop Server")
        print(f"{'='*50}")
        print(f"  Listening on: {local_ip}:{self.port}")
        print(f"  Service name: {SERVICE_NAME} ({hostname})")
        print(f"  Saving to: {os.getcwd()}")
        print(f"{'='*50}")
        print(f"\n  Waiting for connections...")
        print(f"  (Press Esc or Ctrl+C to stop)\n")

        # Set terminal to raw mode for key detection
        global _original_terminal_settings
        try:
            _original_terminal_settings = termios.tcgetattr(sys.stdin)
            self._old_settings = _original_terminal_settings
            tty.setcbreak(sys.stdin.fileno())

            # Register cleanup handlers
            atexit.register(_restore_terminal)
            signal.signal(signal.SIGTERM, _signal_handler)
            signal.signal(signal.SIGHUP, _signal_handler)
        except Exception:
            self._old_settings = None

        # Start key listener thread
        key_thread = threading.Thread(target=self._key_listener, daemon=True)
        key_thread.start()

        try:
            self.httpd.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            self._stop_event.set()
            self.stop()

    def stop(self):
        """Stop the server and unregister mDNS."""
        # Restore terminal settings first
        global _original_terminal_settings
        _restore_terminal()
        self._old_settings = None

        print("\n  Shutting down...")

        if self.zeroconf and self.service_info:
            try:
                self.zeroconf.unregister_service(self.service_info)
                self.zeroconf.close()
            except Exception:
                pass
            self.zeroconf = None
            self.service_info = None

        if self.httpd:
            self.httpd.server_close()
            self.httpd = None

        print("  Goodbye!\n")


def main():
    parser = argparse.ArgumentParser(
        description="Receive images from Android over WiFi"
    )
    parser.add_argument(
        "--port", "-p",
        type=int,
        default=0,
        help="Port to listen on (default: auto)"
    )

    args = parser.parse_args()

    server = ImageDropServer(port=args.port)
    server.start()


if __name__ == "__main__":
    main()
