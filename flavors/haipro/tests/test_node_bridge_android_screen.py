"""Host unit tests for AndroidScreenBackend (no real Android device required)."""
import importlib.util
import pathlib
import subprocess
import unittest

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_android_screen", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)


def fake_jpeg(width, height, size=2048):
    head = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
    sof = b"\xff\xc0\x00\x11\x08" + height.to_bytes(2, "big") + width.to_bytes(2, "big") + b"\x03\x01\x22\x00\x02\x11\x01\x03\x11\x01"
    body = head + sof
    return body + b"\x00" * max(0, size - len(body) - 2) + b"\xff\xd9"


class RecordingRunner:
    def __init__(self, stdout_map=None, returncode=0):
        self.calls = []
        self.stdout_map = stdout_map or {}
        self.returncode = returncode

    def __call__(self, argv, **kwargs):
        self.calls.append((list(argv), kwargs))
        assert kwargs.get("shell") is False, "shell=False is mandatory"
        if argv[0] == bridge.AndroidScreenBackend.SCREENCAP:
            pathlib.Path(argv[-1]).write_bytes(b"\x89PNG\r\n\x1a\nfake")
        if argv[0] == bridge.AndroidScreenBackend.UIAUTOMATOR:
            xml = (
                b'<?xml version="1.0" encoding="UTF-8"?>'
                b'<hierarchy rotation="0">'
                b'<node index="0" package="com.example.app" class="android.widget.Button" '
                b'text="Confirm" content-desc="OK" bounds="[100,200][300,280]" />'
                b'</hierarchy>'
            )
            pathlib.Path(argv[-1]).write_bytes(xml)
        out = self.stdout_map.get(tuple(argv), b"")
        return subprocess.CompletedProcess(argv, self.returncode, out, b"")


class AndroidScreenBackendTest(unittest.TestCase):
    def test_info_prefers_override_size(self):
        wm = (bridge.AndroidScreenBackend.WM, "size")
        runner = RecordingRunner({wm: b"Physical size: 1080x2424\nOverride size: 720x1600\n"})
        backend = bridge.AndroidScreenBackend(runner=runner)
        self.assertEqual(backend.info(), {"platform": "Android", "width": 720, "height": 1600, "scale": 1})

    def test_info_falls_back_to_physical_size(self):
        wm = (bridge.AndroidScreenBackend.WM, "size")
        runner = RecordingRunner({wm: b"Physical size: 1080x2424\n"})
        backend = bridge.AndroidScreenBackend(runner=runner)
        self.assertEqual(backend.info(), {"platform": "Android", "width": 1080, "height": 2424, "scale": 1})

    def test_driver_screenshot_and_snapshot(self):
        wm = (bridge.AndroidScreenBackend.WM, "size")
        runner = RecordingRunner({wm: b"Physical size: 1080x2424\n"})

        def fake_encoder(src, target, width, quality):
            data = fake_jpeg(width, int(width * 2424 / 1080))
            pathlib.Path(target).write_bytes(data)
            return data

        driver = bridge.ScreenDriver(bridge.AndroidScreenBackend(runner=runner, encoder=fake_encoder))
        shot = driver.handle("screen.screenshot", {"maxWidth": 720})
        self.assertEqual(shot["mime"], "image/jpeg")
        self.assertEqual(shot["coordinateSpace"], {"width": 1080, "height": 2424})
        snap = driver.handle("screen.snapshot", {"maxElements": 10})
        self.assertEqual(snap["app"], "com.example.app")
        self.assertEqual(len(snap["elements"]), 1)
        el = snap["elements"][0]
        self.assertEqual(el["title"], "Confirm")
        self.assertEqual(el["description"], "OK")
        self.assertAlmostEqual(el["x"], round(100 / 1080.0, 4))

    def test_input_actions_use_fixed_argv_without_shell(self):
        wm = (bridge.AndroidScreenBackend.WM, "size")
        runner = RecordingRunner({wm: b"Physical size: 1000x2000\n"})
        driver = bridge.ScreenDriver(bridge.AndroidScreenBackend(runner=runner))
        driver.handle("screen.click", {"x": 0.5, "y": 0.25, "count": 2})
        driver.handle("screen.type", {"text": "hello world\nnext"})
        driver.handle("screen.press", {"key": "back"})
        driver.handle("screen.scroll", {"dy": 3, "x": 0.5, "y": 0.5})
        driver.handle("screen.launch", {"app": "com.macedonga.visor"})
        argvs = [argv for argv, _ in runner.calls]
        self.assertIn([bridge.AndroidScreenBackend.INPUT, "tap", "500", "500"], argvs)
        self.assertIn([bridge.AndroidScreenBackend.INPUT, "text", "hello%sworld"], argvs)
        self.assertIn([bridge.AndroidScreenBackend.INPUT, "keyevent", "66"], argvs)
        self.assertIn([bridge.AndroidScreenBackend.INPUT, "text", "next"], argvs)
        self.assertIn([bridge.AndroidScreenBackend.INPUT, "keyevent", "4"], argvs)
        self.assertIn([bridge.AndroidScreenBackend.INPUT, "swipe", "500", "1000", "500", "760", "200"], argvs)
        self.assertIn([bridge.AndroidScreenBackend.MONKEY, "-p", "com.macedonga.visor", "-c", "android.intent.category.LAUNCHER", "1"], argvs)


if __name__ == "__main__":
    unittest.main()
