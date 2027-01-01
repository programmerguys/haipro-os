"""Opt-in macOS screen backend for the signed Taku Connect host.

The bridge retains its task validation, serialization and signed replies. Only
the host executes screen capture, accessibility and input. A lost receipt must
never trigger another click or a retry via the old local driver.
"""
import base64
import binascii
import http.client
import json
import os
import pathlib
import socket
import stat
import struct
import sys


def _peer_uid(sock):
    if sys.platform == "darwin":
        # Darwin SOL_LOCAL / LOCAL_PEERCRED returns xucred {version, uid, ...}.
        data = sock.getsockopt(0, socket.LOCAL_PEERCRED, 256)
        return struct.unpack_from("=II", data)[1]
    if hasattr(socket, "SO_PEERCRED"):  # Linux test hosts
        return struct.unpack("=iII", sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[1]
    raise PermissionError("Cannot verify local peer")


class _HostConnection(http.client.HTTPConnection):
    def __init__(self, path, timeout):
        super().__init__("localhost", timeout=timeout)
        self.path = path

    def connect(self):
        path = self.path
        if not path.is_absolute():
            raise PermissionError("Expected absolute Unix socket path")
        for item, check in ((path.parent, stat.S_ISDIR), (path, stat.S_ISSOCK)):
            metadata = item.lstat()
            if not check(metadata.st_mode) or metadata.st_uid != os.geteuid() or metadata.st_mode & 0o077:
                raise PermissionError("Expected a private socket and state directory")
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(os.fspath(path))
        if _peer_uid(self.sock) != os.geteuid():
            raise PermissionError("Unexpected host uid")


class HostScreenBackend:
    def __init__(self, path, local, error, timeout):
        self.path = pathlib.Path(path)
        self.error = error
        self.timeout = timeout
        # Only JPEG encoding and opening an app stay in the local bridge.
        self.encode = local.encode
        self.launch = local.launch

    def _action(self, action, **fields):
        body = json.dumps(dict(action=action, **fields), allow_nan=False, separators=(",", ":")).encode()
        limit = (64 if action == "screenshot" else 2) * 1024 * 1024
        connection = _HostConnection(self.path, self.timeout)
        try:
            connection.request("POST", "/v1/screen/action", body, {"Content-Type": "application/json"})
            with connection.getresponse() as reply:
                status = reply.status
                data = reply.read(limit + 1)
                if len(data) > limit or reply.length:
                    raise self.error("SCREEN_HOST_INVALID_REPLY", 502)
        except (socket.timeout, TimeoutError):
            raise self.error("SCREEN_TIMEOUT", 504) from None
        except (OSError, http.client.HTTPException, struct.error):
            raise self.error("SCREEN_HOST_UNAVAILABLE", 503) from None
        finally:
            connection.close()
        try:
            result = json.loads(data)
        except (ValueError, RecursionError):
            raise self.error("SCREEN_HOST_INVALID_REPLY", 502) from None
        if not isinstance(result, dict):
            raise self.error("SCREEN_HOST_INVALID_REPLY", 502)
        if result.get("error") in ("SCREEN_CAPTURE_DENIED", "ACCESSIBILITY_DENIED", "SCREEN_PERMISSION_REQUIRED"):
            raise self.error("SCREEN_PERMISSION_REQUIRED", 403)
        if result.get("error") == "HELPER_TIMEOUT":
            raise self.error("SCREEN_TIMEOUT", 504)
        if status != 200 or result.get("ok") is not True or result.get("error"):
            raise self.error("SCREEN_COMMAND_FAILED", 502)
        return result

    def info(self):
        displays = self._action("info").get("displays")
        if not isinstance(displays, list):
            raise self.error("SCREEN_HOST_INVALID_REPLY", 502)
        main = next((d for d in displays if isinstance(d, dict) and d.get("index") == 0), None)
        if not main or main.get("main") is not True:
            raise self.error("SCREEN_UNAVAILABLE", 503)
        width, height, scale = main.get("width"), main.get("height"), main.get("scale", 1)
        if (not all(type(v) in (int, float) and 1 <= v <= 16384 and v == int(v) for v in (width, height))
                or type(scale) not in (float, int) or not 0 < scale <= 16):
            raise self.error("SCREEN_HOST_INVALID_REPLY", 502)
        return {"platform": "macOS", "width": int(width), "height": int(height), "scale": scale}

    def capture(self, path):
        data = self._action("screenshot", display=0).get("png")
        try:
            png = base64.b64decode(data, validate=True) if isinstance(data, str) else b""
        except (ValueError, binascii.Error):
            raise self.error("SCREEN_CAPTURE_FAILED", 502) from None
        if not png.startswith(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR") or not png.endswith(b"\x00\x00\x00\x00IEND\xaeB\x60\x82"):
            raise self.error("SCREEN_CAPTURE_FAILED", 502)
        pathlib.Path(path).write_bytes(png)

    def snapshot(self, max_elements):
        tree = self._action("snapshot", maxElements=max_elements).get("snapshot")
        if not isinstance(tree, dict) or not isinstance(tree.get("elements"), list):
            raise self.error("SCREEN_SNAPSHOT_FAILED", 502)
        return tree

    def click(self, x, y, button, count):
        self._action("double_click" if count == 2 else "click", display=0, x=x, y=y, button=button)

    def type_text(self, text):
        self._action("text", text=text)

    def press(self, key, modifiers):
        self._action("press", key=key, modifiers=modifiers)

    def scroll(self, dx, dy, x=None, y=None):
        where = {"preserveCursor": True} if x is None else {"x": x, "y": y}
        self._action("scroll", display=0, dx=-dx, dy=-dy, units="line", **where)
