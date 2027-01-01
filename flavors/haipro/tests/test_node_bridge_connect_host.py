"""Exercise the Mac-only Connect adapter over a private Unix socket, with no desktop input."""
import base64
import http.server
import importlib.util
import json
import os
import pathlib
import socket
import socketserver
import tempfile
import threading
import unittest
from unittest import mock

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("connect_test_bridge", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)
host = bridge._load_sibling("taku_connect_screen")

PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4//8/AwAI/AL+KDvW"
                       "WQAAAABJRU5ErkJggg==")


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append((self.path, payload))
        if self.server.disconnect:
            self.connection.shutdown(socket.SHUT_RDWR)
            return
        status, body = self.server.responses.get(payload["action"], (200, {"ok": True}))
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class ConnectHostTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(dir="/tmp")
        self.addCleanup(folder.cleanup)
        self.socket = pathlib.Path(folder.name) / "host.sock"
        self.server = socketserver.UnixStreamServer(str(self.socket), Handler)
        self.socket.chmod(0o600)
        self.server.calls = []
        self.server.disconnect = False
        self.server.responses = {
            "info": (200, {"ok": True, "displays": [
                {"index": 1, "main": False, "width": 2560, "height": 1440},
                {"index": 0, "main": True, "width": 1440.0, "height": 960.0, "scale": 2},
            ]}),
            "screenshot": (200, {"ok": True, "png": base64.b64encode(PNG).decode()}),
            "snapshot": (200, {"ok": True, "snapshot": {"app": "Editor", "window": "Document",
                            "elements": [{"role": "AXButton", "x": 720, "y": 480, "w": 72, "h": 96}]}}),
        }
        thread = threading.Thread(target=self.server.serve_forever, args=(.01,), daemon=True)
        thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(self.server.shutdown)
        self.local = mock.Mock(spec=bridge.MacScreenBackend)
        self.backend = host.HostScreenBackend(self.socket, self.local, bridge.BridgeError, 2)
        self.driver = bridge.ScreenDriver(self.backend)

    def test_opt_in_and_unset(self):
        with mock.patch.object(bridge, "MacScreenBackend", return_value=self.local), mock.patch.dict(os.environ, {}):
            os.environ.pop("TAKU_CONNECT_HOST_SOCKET", None)
            self.assertIs(bridge._mac_screen_backend(), self.local)
            os.environ["TAKU_CONNECT_HOST_SOCKET"] = str(self.socket)
            self.assertEqual(bridge._mac_screen_backend().info()["width"], 1440)
            os.environ["TAKU_CONNECT_HOST_SOCKET"] = ""
            with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_HOST_UNAVAILABLE"):
                bridge._mac_screen_backend().info()
            with mock.patch.object(bridge, "_load_sibling", return_value=None):
                with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_HOST_UNAVAILABLE"):
                    bridge._mac_screen_backend()

    def test_screen_driver_validation_and_input_mapping(self):
        for task, args in [("click", {"x": 1.1, "y": 0}), ("type", {"text": ""}), ("press", {"key": "z"})]:
            with self.assertRaisesRegex(bridge.BridgeError, "INPUT_INVALID"):
                self.driver.handle("screen." + task, args)
        # Even rejecting an out-of-bounds click can require a display lookup.
        self.assertTrue(all(args["action"] == "info" for _, args in self.server.calls))
        self.driver.handle("screen.click", {"x": .25, "y": .5})
        self.driver.handle("screen.click", {"space": "screen", "x": 4, "y": 86, "button": "right", "count": 2})
        self.driver.handle("screen.type", {"text": "剪辑\n🌤️"})
        self.driver.handle("screen.press", {"key": "s", "modifiers": ["cmd"]})
        self.driver.handle("screen.scroll", {"dx": 2, "dy": -4})
        self.driver.handle("screen.scroll", {"x": .5, "y": .125, "dy": 5})
        self.assertTrue(all(path == "/v1/screen/action" for path, _ in self.server.calls))
        self.assertEqual([args for _, args in self.server.calls if args["action"] != "info"], [
            {"action": "click", "display": 0, "x": 360, "y": 480, "button": "left"},
            {"action": "double_click", "display": 0, "x": 4, "y": 86, "button": "right"},
            {"action": "text", "text": "剪辑\n🌤️"},
            {"action": "press", "key": "s", "modifiers": ["cmd"]},
            {"action": "scroll", "display": 0, "dx": -2, "dy": 4, "preserveCursor": True, "units": "line"},
            {"action": "scroll", "display": 0, "x": 720, "y": 120, "dx": 0, "dy": -5, "units": "line"},
        ])
        self.assertFalse(self.local.mock_calls)

    def test_images_and_tree_still_go_through_bridge(self):
        def encode(source, target, width, quality):
            self.assertEqual(source.read_bytes(), PNG)
            self.assertEqual(width, 640)
            return b"\xff\xd8\xff\xc0\x00\x11\x08\x01\xae\x02\x80" + bytes(16) + b"\xff\xd9"
        self.local.encode.side_effect = encode
        result = self.driver.handle("screen.screenshot", {"maxWidth": 640})
        self.assertEqual(result["coordinateSpace"], {"width": 1440, "height": 960})
        self.assertEqual((result["mime"], result["width"]), ("image/jpeg", 640))
        self.assertEqual(self.server.calls[-1][1], {"action": "screenshot", "display": 0})
        tree = self.driver.handle("screen.snapshot", {"maxElements": 10})
        self.assertEqual(self.server.calls[-1][1], {"action": "snapshot", "maxElements": 10})
        self.assertEqual(tree["elements"], [{"role": "AXButton", "x": .5, "y": .5, "w": .05, "h": .1}])
        self.driver.handle("screen.launch", {"app": "com.apple.Safari"})
        self.local.launch.assert_called_once_with("com.apple.Safari")
        self.local.capture.assert_not_called()
        self.local.snapshot.assert_not_called()

    def test_host_refusals_and_corrupt_data(self):
        for code in ("SCREEN_CAPTURE_DENIED", "ACCESSIBILITY_DENIED"):
            self.server.responses["screenshot"] = (403, {"ok": False, "error": code})
            with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_PERMISSION_REQUIRED") as caught:
                self.driver.handle("screen.screenshot", {})
            self.assertEqual(caught.exception.status, 403)
        for value in ("!", "YQ==", None):
            self.server.responses["screenshot"] = (200, {"ok": True, "png": value})
            with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_CAPTURE_FAILED"):
                self.driver.handle("screen.screenshot", {})
        self.server.responses["snapshot"] = (200, {"ok": True, "snapshot": {"elements": "bad"}})
        with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_SNAPSHOT_FAILED"):
            self.driver.handle("screen.snapshot", {})
        self.server.responses["info"] = (200, {"ok": True, "displays": [{"index": 1, "main": False}]})
        with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_UNAVAILABLE"):
            self.driver.handle("screen.info", {})
        self.assertFalse(self.local.mock_calls)

    def test_lost_or_bad_receipt_cannot_replay_an_action(self):
        self.server.disconnect = True
        with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_HOST_UNAVAILABLE"):
            self.backend.click(1, 1, "left", 1)
        self.assertEqual(len(self.server.calls), 1)
        self.server.disconnect = False
        for status, body in [(200, b"bad"), (302, {"ok": True}), (200, {"ok": 1}), (200, {"ok": False})]:
            self.server.responses["text"] = (status, body)
            count = len(self.server.calls)
            with self.assertRaises(bridge.BridgeError):
                self.backend.type_text("only once")
            self.assertEqual(len(self.server.calls), count + 1)
        self.assertFalse(self.local.mock_calls)

    def test_require_private_local_socket_and_same_uid(self):
        with mock.patch.object(host, "_peer_uid", return_value=os.geteuid() + 1):
            with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_HOST_UNAVAILABLE"):
                self.backend.info()
        self.socket.chmod(0o666)
        with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_HOST_UNAVAILABLE"):
            self.backend.info()
        self.socket.chmod(0o600)
        self.socket.parent.chmod(0o755)
        with self.assertRaisesRegex(bridge.BridgeError, "SCREEN_HOST_UNAVAILABLE"):
            self.backend.info()
        self.assertFalse(self.server.calls)


if __name__ == "__main__":
    unittest.main()
