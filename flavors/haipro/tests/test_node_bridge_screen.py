"""Host tests for the Mac screen driver: screen.info, screen.snapshot, screen.screenshot, screen.click,
screen.type, screen.press, screen.scroll and screen.launch.

Nothing here touches the real display. ``ScreenDriver`` runs over a fake backend (validation, coordinate
mapping, the screenshot byte budget, the UI tree clean-up, the signed answer bound to the request, over real
HTTP); ``MacScreenBackend`` runs over a recording command runner and a recording CoreGraphics stand-in, so its
argv (absolute, no shell), permission refusals and input events are checked on any machine.
"""
import base64
import http.server
import importlib.util
import json
import pathlib
import subprocess
import threading
import time
import unittest
import urllib.request

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_screen", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"
ALL = list(bridge.SCREEN_TASKS)


def fake_jpeg(width, height, size):
    """A JPEG-shaped byte string with a real SOF0 header and ``size`` bytes in total."""
    head = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
    sof = b"\xff\xc0\x00\x11\x08" + height.to_bytes(2, "big") + width.to_bytes(2, "big") + b"\x03\x01\x22\x00\x02\x11\x01\x03\x11\x01"
    body = head + sof
    return body + b"\x00" * max(0, size - len(body) - 2) + b"\xff\xd9"


class FakeBackend:
    """A 1512x982-point display (2x). An encode's size grows with width and quality, like a real JPEG."""

    def __init__(self, bytes_per_pixel_quality=0.0015):
        self.calls = []
        self.factor = bytes_per_pixel_quality
        self.tree = {"app": "Notes", "window": "Shopping list", "elements": []}

    def info(self):
        return {"platform": "macOS", "width": 1512, "height": 982, "scale": 2}

    def capture(self, path):
        self.calls.append(("capture",))
        pathlib.Path(path).write_bytes(b"png")

    def encode(self, source, target, width, quality):
        self.calls.append(("encode", width, quality))
        height = int(round(width * 982 / 1512))
        data = fake_jpeg(width, height, int(width * height * quality * self.factor))
        pathlib.Path(target).write_bytes(data)
        return data

    def snapshot(self, max_elements):
        self.calls.append(("snapshot", max_elements))
        return self.tree

    def click(self, x, y, button, count):
        self.calls.append(("click", x, y, button, count))

    def type_text(self, text):
        self.calls.append(("type", text))

    def press(self, key, modifiers):
        self.calls.append(("press", key, modifiers))

    def scroll(self, dx, dy, x=None, y=None):
        self.calls.append(("scroll", dx, dy, x, y))

    def launch(self, app):
        self.calls.append(("launch", app))


class FakeGraphics:
    def __init__(self, capture=True, trusted=True):
        self.events = []
        self.capture, self.trusted = capture, trusted

    def display(self):
        return 1512, 982, 2.0

    def capture_allowed(self):
        return self.capture

    def input_allowed(self):
        return self.trusted

    def mouse(self, kind, x, y, button=0, clicks=1):
        self.events.append(("mouse", kind, x, y, button, clicks))

    def key(self, code, down, flags=0):
        self.events.append(("key", code, down, flags))

    def unicode(self, text):
        self.events.append(("unicode", text))

    def wheel(self, vertical, horizontal):
        self.events.append(("wheel", vertical, horizontal))


class Runner:
    """Records argv; answers like the real tool would (screencapture writes the file, osascript prints JSON)."""

    def __init__(self, returncode=0, stdout=b"", stderr=b""):
        self.calls = []
        self.returncode, self.stdout, self.stderr = returncode, stdout, stderr

    def __call__(self, argv, **options):
        self.calls.append((argv, options))
        if self.returncode == 0 and argv[0] == bridge.MacScreenBackend.SCREENCAPTURE:
            pathlib.Path(argv[-1]).write_bytes(b"png")
        if self.returncode == 0 and argv[0] == bridge.MacScreenBackend.SIPS:
            pathlib.Path(argv[-1]).write_bytes(fake_jpeg(int(argv[argv.index("--resampleWidth") + 1]), 600, 2000))
        return subprocess.CompletedProcess(argv, self.returncode, self.stdout, self.stderr)


class ScreenBase(unittest.TestCase):
    def setUp(self):
        self.backend = FakeBackend()
        self.driver = bridge.ScreenDriver(self.backend, clock=lambda: 1_800_000_000.0)
        self.ids = iter("rt_{:024x}".format(n) for n in range(1, 10_000))

    def node(self, tasks=ALL):
        return bridge.Node("mac-mini", SECRET, list(tasks), bridge.Deliverer("none"), screen=self.driver)

    def dispatch(self, node, task, task_input):
        task_id = next(self.ids)
        body = json.dumps({"eventId": task_id, "taskId": task_id, "node": "mac-mini", "task": task, "input": task_input}).encode("utf-8")
        timestamp = str(int(time.time()))
        headers = {"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": timestamp,
                   "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "POST", bridge.DISPATCH_PATH, body)}
        status, answer = node.dispatch(headers, body)
        envelope = answer["result"]
        bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, bridge.DISPATCH_PATH,
                      envelope["payload"].encode("utf-8"))
        payload = json.loads(envelope["payload"])
        self.assertEqual((payload["requestId"], payload["node"], payload["task"]), (task_id, "mac-mini", task))
        self.assertEqual(status, 200)
        return payload["result"]

    def refuses(self, code, function, *args):
        with self.assertRaises(bridge.BridgeError) as caught:
            function(*args)
        self.assertEqual(caught.exception.code, code)
        return caught.exception


class NodeTests(ScreenBase):
    def test_screen_tasks_are_opt_in_and_need_a_driver(self):
        self.refuses("SCREEN_DRIVER_REQUIRED", bridge.Node, "mac-mini", SECRET, ["screen.info"], bridge.Deliverer("none"))
        node = bridge.Node("mac-mini", SECRET, ["echo"], bridge.Deliverer("none"), screen=self.driver)
        self.refuses("TASK_NOT_ALLOWED", self.dispatch, node, "screen.click", {"x": 0.5, "y": 0.5})
        self.assertEqual(self.backend.calls, [], "A task not named in --tasks never reaches the display")
        self.assertNotIn("screen", node.health())
        self.assertEqual(self.node(["screen.info", "screen.screenshot"]).health()["screen"], ["info", "screenshot"])
        for name in bridge.SCREEN_TASKS:
            self.assertIn(name, bridge.BUILTIN_TASKS, "--help lists " + name)

    def test_info_reports_only_enabled_operations(self):
        info = self.dispatch(self.node(["screen.info", "screen.screenshot", "screen.click"]), "screen.info", {})
        self.assertEqual(info, {"platform": "macOS", "width": 1512, "height": 982, "scale": 2, "capabilities": ["screenshot", "click"]})
        self.assertEqual(self.dispatch(self.node(), "screen.info", {})["capabilities"], list(bridge.SCREEN_OPERATIONS))

    def test_refused_call_can_be_sent_again(self):
        node = self.node()
        self.refuses("INPUT_INVALID", self.dispatch, node, "screen.click", {"x": 2, "y": 0.5})
        self.assertEqual(node.guard.seen, {}, "A refused screen call leaves no replay entry")

    def test_non_mac_refuses_to_start(self):
        self.refuses("SCREEN_REQUIRES_MACOS", bridge.MacScreenBackend, Runner(), None, lambda: "Linux")


class ScreenshotTests(ScreenBase):
    def test_screenshot_fits_one_signed_answer(self):
        shot = self.dispatch(self.node(), "screen.screenshot", {})
        data = base64.b64decode(shot["data"])
        self.assertEqual(data[:2], b"\xff\xd8")
        self.assertEqual((shot["width"], shot["height"]), bridge.jpeg_size(data))
        self.assertEqual(shot["coordinateSpace"], {"width": 1512, "height": 982})
        self.assertEqual(shot["capturedAt"], 1_800_000_000_000)
        self.assertLessEqual(bridge._wire_size(shot), bridge.SCREEN_WIRE_BYTES)
        encodes = [c for c in self.backend.calls if c[0] == "encode"]
        self.assertEqual(encodes[0], ("encode", 1024, bridge.SCREEN_QUALITIES[0]), "First try: the requested width at the best quality")
        self.assertEqual(self.backend.calls[0], ("capture",), "One capture per screenshot")
        self.assertEqual(sum(1 for c in self.backend.calls if c[0] == "capture"), 1)
        self.assertGreater(len(encodes), 1, "A frame over budget is encoded again, smaller")

    def test_small_requests_keep_their_width(self):
        self.backend.factor = 0.00001
        shot = self.dispatch(self.node(), "screen.screenshot", {"maxWidth": 640})
        self.assertEqual(shot["width"], 640)
        self.assertEqual(shot["quality"], bridge.SCREEN_QUALITIES[0])

    def test_hopeless_frame_is_refused_not_truncated(self):
        self.backend.factor = 1.0
        self.refuses("SCREEN_IMAGE_TOO_LARGE", self.dispatch, self.node(), "screen.screenshot", {})

    def test_screenshot_over_http_stays_under_64_kib(self):
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), bridge.make_handler(self.node()))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        task_id = next(self.ids)
        body = json.dumps({"eventId": task_id, "taskId": task_id, "node": "mac-mini", "task": "screen.screenshot", "input": {"maxWidth": 1600}}).encode()
        timestamp = str(int(time.time()))
        request = urllib.request.Request("http://127.0.0.1:{}{}".format(server.server_address[1], bridge.DISPATCH_PATH), data=body, method="POST",
                                         headers={"Content-Type": "application/json", "X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": timestamp,
                                                  "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "POST", bridge.DISPATCH_PATH, body)})
        with urllib.request.urlopen(request, timeout=10) as response:
            raw = response.read()
        self.assertLessEqual(len(raw), 65536, "The phone reads at most 64 KiB")
        envelope = json.loads(raw.decode("utf-8"))["result"]
        bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, bridge.DISPATCH_PATH, envelope["payload"].encode())
        self.assertTrue(json.loads(envelope["payload"])["result"]["data"])

    def test_bad_width_is_refused(self):
        for value in (100, 5000, "800", True):
            self.refuses("INPUT_INVALID", self.dispatch, self.node(), "screen.screenshot", {"maxWidth": value})


class InputTests(ScreenBase):
    def test_click_maps_normalized_and_screen_coordinates(self):
        node = self.node()
        answer = self.dispatch(node, "screen.click", {"x": 0.5, "y": 0.25})
        self.assertEqual(self.backend.calls[-1], ("click", 756.0, 245.5, "left", 1))
        self.assertEqual((answer["screenX"], answer["screenY"]), (756, 246))
        self.dispatch(node, "screen.click", {"x": 1.0, "y": 1.0})
        self.assertEqual(self.backend.calls[-1][1:3], (1511, 981), "The far edge stays on the display")
        self.dispatch(node, "screen.click", {"x": 100, "y": 20, "space": "screen", "button": "right", "count": 2})
        self.assertEqual(self.backend.calls[-1], ("click", 100.0, 20.0, "right", 2))

    def test_click_refusals(self):
        node = self.node()
        for task_input in ({"x": 1.1, "y": 0.5}, {"x": -0.1, "y": 0}, {"x": 0.5}, {"x": True, "y": 0.5}, {"x": "1", "y": 0.5},
                           {"x": 1512, "y": 0, "space": "screen"}, {"x": 1.5, "y": 2, "space": "screen"}, {"x": 1, "y": 1, "space": "pixels"},
                           {"x": 0.5, "y": 0.5, "button": "middle"}, {"x": 0.5, "y": 0.5, "count": 3}, {"x": 0.5, "y": 0.5, "shell": "ls"}):
            self.refuses("INPUT_INVALID", self.dispatch, node, "screen.click", task_input)
        self.assertFalse([c for c in self.backend.calls if c[0] == "click"])

    def test_type_press_scroll_launch(self):
        node = self.node()
        self.assertEqual(self.dispatch(node, "screen.type", {"text": "你好\nworld"})["typed"], 8)
        self.assertEqual(self.backend.calls[-1], ("type", "你好\nworld"))
        self.dispatch(node, "screen.press", {"key": "enter"})
        self.dispatch(node, "screen.press", {"key": "c", "modifiers": ["cmd", "shift"]})
        self.assertEqual(self.backend.calls[-1], ("press", "c", ["cmd", "shift"]))
        self.dispatch(node, "screen.scroll", {"dy": 3})
        self.assertEqual(self.backend.calls[-1], ("scroll", 0, 3, None, None))
        self.dispatch(node, "screen.scroll", {"dy": -2, "dx": 1, "x": 0.5, "y": 0.5})
        self.assertEqual(self.backend.calls[-1], ("scroll", 1, -2, 756.0, 491.0))
        self.assertEqual(self.dispatch(node, "screen.launch", {"app": "Visual Studio Code"})["app"], "Visual Studio Code")

    def test_input_refusals(self):
        node = self.node()
        for task, task_input in (("screen.type", {"text": ""}), ("screen.type", {"text": "x" * 2001}), ("screen.type", {"text": "a\x1b[2J"}),
                                 ("screen.type", {"text": 5}), ("screen.press", {"key": "power"}), ("screen.press", {"key": "c"}),
                                 ("screen.press", {"key": "c", "modifiers": ["cmd", "cmd"]}), ("screen.press", {"key": "c", "modifiers": ["hyper"]}),
                                 ("screen.scroll", {"dy": 0}), ("screen.scroll", {"dy": 51}), ("screen.scroll", {"dy": 1, "space": "screen"}),
                                 ("screen.launch", {"app": "-a"}), ("screen.launch", {"app": "/Applications/Evil.app"}),
                                 ("screen.launch", {"app": "Safari; rm"}), ("screen.launch", {"app": "..Evil"}), ("screen.info", {"x": 1})):
            self.refuses("INPUT_INVALID", self.dispatch, node, task, task_input)
        self.assertEqual(self.backend.calls, [])


class SnapshotTests(ScreenBase):
    def test_tree_is_normalized_and_cleaned(self):
        elements = [{"role": "AXButton", "title": "Send\x07 now" + "y" * 400, "x": 756, "y": 491, "w": 151.2, "h": 49.1, "depth": 99},
                    {"role": "AXStaticText", "value": "Milk", "x": "left"}, "garbage"]
        elements += [{"role": "AXCell", "title": "row {}".format(i), "x": 0, "y": 0, "w": 1, "h": 1} for i in range(500)]
        self.backend.tree = {"app": "Notes", "window": "Shopping list", "elements": elements}
        tree = self.dispatch(self.node(), "screen.snapshot", {"maxElements": 400})
        self.assertEqual(self.backend.calls[-1], ("snapshot", 400))
        first = tree["elements"][0]
        self.assertEqual((first["x"], first["y"], first["w"], first["h"], first["depth"]), (0.5, 0.5, 0.1, 0.05, 32))
        self.assertNotIn("\x07", first["title"])
        self.assertLessEqual(len(first["title"]), 200)
        self.assertNotIn("x", tree["elements"][1], "A bad box is dropped, the text kept")
        self.assertTrue(tree["truncated"])
        self.assertLessEqual(bridge._wire_size(tree), bridge.SCREEN_WIRE_BYTES)
        self.assertEqual((tree["app"], tree["width"]), ("Notes", 1512))


class MacBackendTests(unittest.TestCase):
    def backend(self, runner=None, graphics=None):
        self.runner = runner or Runner()
        self.graphics = graphics or FakeGraphics()
        return bridge.MacScreenBackend(self.runner, self.graphics)

    def test_commands_are_absolute_argv_without_a_shell(self):
        mac = self.backend()
        import tempfile
        with tempfile.TemporaryDirectory() as folder:
            source = pathlib.Path(folder) / "s.png"
            mac.capture(source)
            data = mac.encode(source, pathlib.Path(folder) / "s.jpg", 960, 48)
        self.assertEqual(bridge.jpeg_size(data)[0], 960)
        mac.launch("com.apple.Safari")
        mac.launch("Visual Studio Code")
        argvs = [argv for argv, _ in self.runner.calls]
        self.assertEqual(argvs[0][:5], ["/usr/sbin/screencapture", "-x", "-m", "-t", "png"])
        self.assertEqual(argvs[1][:7], ["/usr/bin/sips", "-s", "format", "jpeg", "-s", "formatOptions", "48"])
        self.assertEqual(argvs[2], ["/usr/bin/open", "-b", "com.apple.Safari"])
        self.assertEqual(argvs[3], ["/usr/bin/open", "-a", "Visual Studio Code"])
        for argv, options in self.runner.calls:
            self.assertTrue(argv[0].startswith("/"))
            self.assertFalse(options.get("shell"))
            self.assertIn("timeout", options)

    def test_permissions_are_checked_first(self):
        mac = self.backend(graphics=FakeGraphics(capture=False, trusted=False))
        refuse = lambda f, *a: self.assertRaisesRegex(bridge.BridgeError, "SCREEN_PERMISSION_REQUIRED", f, *a)
        refuse(mac.capture, "/nonexistent/s.png")
        refuse(mac.click, 1, 1, "left", 1)
        refuse(mac.type_text, "hi")
        refuse(mac.snapshot, 10)
        self.assertEqual(self.runner.calls, [], "No command runs without the permission")
        self.assertEqual(self.graphics.events, [])

    def test_failures_map_to_codes(self):
        mac = self.backend(Runner(returncode=1))
        self.assertRaisesRegex(bridge.BridgeError, "SCREEN_CAPTURE_FAILED", mac.capture, "/nonexistent/s.png")
        self.assertRaisesRegex(bridge.BridgeError, "APP_NOT_FOUND", mac.launch, "NoSuchApp")
        denied = self.backend(Runner(returncode=1, stderr=b"execution error: not allowed assistive access. (-1719)"))
        self.assertRaisesRegex(bridge.BridgeError, "SCREEN_PERMISSION_REQUIRED", denied.snapshot, 10)

        def slow(argv, **options):
            raise subprocess.TimeoutExpired(argv, options["timeout"])
        self.assertRaisesRegex(bridge.BridgeError, "SCREEN_TIMEOUT", bridge.MacScreenBackend(slow, FakeGraphics()).launch, "Safari")

    def test_snapshot_parses_the_script_output(self):
        mac = self.backend(Runner(stdout=json.dumps({"app": "Notes", "elements": [{"role": "AXButton"}]}).encode()))
        self.assertEqual(mac.snapshot(5)["app"], "Notes")
        argv = self.runner.calls[0][0]
        self.assertEqual(argv[:4], ["/usr/bin/osascript", "-l", "JavaScript", "-e"])
        self.assertEqual(argv[-1], "5")
        self.assertRaisesRegex(bridge.BridgeError, "SCREEN_SNAPSHOT_FAILED", self.backend(Runner(stdout=b"nope")).snapshot, 5)

    def test_input_events(self):
        mac = self.backend()
        mac.click(10, 20, "left", 1)
        self.assertEqual(self.graphics.events, [("mouse", 5, 10, 20, 0, 1), ("mouse", 1, 10, 20, 0, 1), ("mouse", 2, 10, 20, 0, 1)])
        self.graphics.events.clear()
        mac.click(10, 20, "right", 2)
        self.assertEqual([e[1] for e in self.graphics.events], [5, 3, 4, 3, 4])
        self.assertEqual(self.graphics.events[-1][-1], 2, "The second click carries click state 2 (a double click)")
        self.graphics.events.clear()
        mac.type_text("ab\ncd" + "x" * 20)
        self.assertEqual(self.graphics.events[0], ("unicode", "ab"))
        self.assertEqual(self.graphics.events[1:3], [("key", 36, True, 0), ("key", 36, False, 0)])
        self.assertTrue(all(len(e[1]) <= 16 for e in self.graphics.events if e[0] == "unicode"))
        self.graphics.events.clear()
        mac.press("c", ["cmd", "shift"])
        self.assertEqual(self.graphics.events, [("key", 8, True, 0x120000), ("key", 8, False, 0x120000)])
        self.graphics.events.clear()
        mac.scroll(0, 3, 5, 6)
        self.assertEqual(self.graphics.events, [("mouse", 5, 5, 6, 0, 1), ("wheel", -3, 0)])

    @unittest.skipUnless(bridge.platform.system() == "Darwin", "CoreGraphics exists only on macOS")
    def test_coregraphics_loads_on_macos(self):
        width, height, scale = bridge._CoreGraphics().display()  # Reads the display size only; posts no event.
        self.assertGreater(width, 0)
        self.assertGreater(height, 0)
        self.assertGreater(scale, 0)


if __name__ == "__main__":
    unittest.main()
