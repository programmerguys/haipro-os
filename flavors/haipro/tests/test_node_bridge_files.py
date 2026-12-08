"""Host tests for the Mac bridge controlled read-only files.read task."""
import base64
import importlib.util
import json
import os
import pathlib
import tempfile
import threading
import unittest
from unittest import mock

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_files", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

SECRET = b"0123456789abcdef0123456789abcdef"


class FilesReadTests(unittest.TestCase):
    def setUp(self):
        tmp_base = "/tmp" if bridge.is_sensitive_file_path(tempfile.gettempdir()) else None
        self.tmp = tempfile.TemporaryDirectory(dir=tmp_base)
        self.root = pathlib.Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_read_markdown_and_json_utf8(self):
        md = self.root / "report.md"
        md.write_text("# 盘点报告\n\n- 第一项\n", encoding="utf-8")
        res = bridge.read_safe_file({"path": str(md)})
        self.assertTrue(res["ok"])
        self.assertEqual(res["name"], "report.md")
        self.assertEqual(res["mimeType"], "text/markdown")
        self.assertEqual(res["encoding"], "utf-8")
        self.assertFalse(res["truncated"])
        self.assertIn("盘点报告", res["content"])
        self.assertEqual(res["sizeBytes"], len(md.read_bytes()))

    def test_read_binary_base64(self):
        png = self.root / "diagram.png"
        raw = b"\x89PNG\r\n\x1a\n\x00\x01\x02\x03"
        png.write_bytes(raw)
        res = bridge.read_safe_file({"path": str(png)})
        self.assertTrue(res["ok"])
        self.assertEqual(res["mimeType"], "image/png")
        self.assertEqual(res["encoding"], "base64")
        self.assertEqual(res["content"], base64.b64encode(raw).decode("ascii"))
        self.assertEqual(res["sizeBytes"], len(raw))
        self.assertFalse(res["truncated"])

    def test_max_bytes_truncation_preserves_utf8_boundary(self):
        cn = self.root / "notes.md"
        cn.write_text("你好世界测试", encoding="utf-8")  # 18 bytes
        res = bridge.read_safe_file({"path": str(cn), "maxBytes": 7})
        self.assertTrue(res["truncated"])
        self.assertEqual(res["content"], "你好")
        self.assertEqual(res["sizeBytes"], 18)

    def test_size_limits_enforced(self):
        big_txt = self.root / "big.txt"
        big_txt.write_bytes(b"a" * (bridge.FILES_MAX_TEXT_BYTES + 1))
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.read_safe_file({"path": str(big_txt)})
        self.assertEqual(ctx.exception.code, "FILE_TOO_LARGE")

        big_bin = self.root / "big.bin"
        big_bin.write_bytes(b"\x00" + b"b" * bridge.FILES_MAX_BINARY_BYTES)
        with self.assertRaises(bridge.BridgeError) as ctx2:
            bridge.read_safe_file({"path": str(big_bin)})
        self.assertEqual(ctx2.exception.code, "FILE_TOO_LARGE")

    def test_sensitive_paths_and_symlink_blocked(self):
        forbidden = [
            "/tmp/app/.env",
            "/tmp/app/.env.local",
            "/tmp/app/prod.env",
            "/tmp/certs/site.pem",
            "/tmp/certs/tls.key",
            "~/.ssh/id_rsa",
            "~/.ssh/id_ed25519",
            "~/.claude/settings.json",
            "~/.claude.json",
            "~/Library/Keychains/login.keychain-db",
            "~/.config/haipro-connect/node.key",
            "~/.config/haipro-connect/owner.token",
            "~/.haipro-bridge/secret",
            "~/.haipro-bridge/mac-mini.key",
            "~/.t3/userdata/statev2.sqlite",
            os.path.join(os.path.expanduser("~"), ".t3", "config.json"),  # The same file by its absolute path.
            "~/.zshrc",
            "~/.zprofile",
            "~/.zshenv",
            "~/.bashrc",
            "~/.bash_profile",
            "~/.bash_history",
            "~/.profile",
            "/tmp/bridge.secret",
            "/tmp/custom.secret",
            "/etc/shadow",
        ]
        for path in forbidden:
            self.assertTrue(bridge.is_sensitive_file_path(path), f"expected sensitive: {path}")
            with self.assertRaises(bridge.BridgeError) as ctx:
                bridge.read_safe_file({"path": path})
            self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")

        # Symlink to .env / .zshrc / .t3 must be blocked after realpath resolution
        env_file = self.root / ".env"
        env_file.write_text("SECRET=123\n", encoding="utf-8")
        link = self.root / "readme.md"
        os.symlink(str(env_file), str(link))
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.read_safe_file({"path": str(link)})
        self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")

        zshrc = self.root / ".zshrc"
        zshrc.write_text("export API_KEY=topsecret\n", encoding="utf-8")
        rc_link = self.root / "shell-notes.txt"
        os.symlink(str(zshrc), str(rc_link))
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.read_safe_file({"path": str(rc_link)})
        self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")

        t3_dir = self.root / ".t3"
        t3_dir.mkdir()
        (t3_dir / "state.txt").write_text("token=abc\n", encoding="utf-8")
        dir_link = self.root / "workspace-link"
        os.symlink(str(t3_dir), str(dir_link))
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.read_safe_file({"path": str(dir_link / "state.txt")})
        self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")

    def test_runtime_secret_file_forbidden_even_with_innocent_name(self):
        secret_file = self.root / "plain-config.txt"
        secret_file.write_text("0123456789abcdef0123456789abcdef\n", encoding="utf-8")
        link = self.root / "alias.md"
        os.symlink(str(secret_file), str(link))
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.read_safe_file({"path": str(secret_file)}, forbidden_paths=(str(secret_file),))
        self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")
        with self.assertRaises(bridge.BridgeError) as ctx2:
            bridge.read_safe_file({"path": str(link)}, forbidden_paths=(str(secret_file),))
        self.assertEqual(ctx2.exception.code, "FILE_PATH_FORBIDDEN")

    def test_toctou_symlink_swap_blocked_by_nofollow(self):
        safe = self.root / "report.md"
        safe.write_text("safe content\n", encoding="utf-8")
        secret = self.root / ".env"
        secret.write_text("TOP_SECRET=leaked\n", encoding="utf-8")

        # Direct _open_nofollow_path on a symlink must fail with FILE_PATH_FORBIDDEN (ELOOP).
        direct_link = self.root / "direct.md"
        os.symlink(str(safe), str(direct_link))
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge._open_nofollow_path(os.path.realpath(str(self.root)) + "/direct.md")
        self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")

        # Simulate TOCTOU: right after realpath() returns safe path, attacker swaps it with symlink to .env.
        real_realpath = os.path.realpath
        swapped = {"done": False}

        def swapping_realpath(path):
            result = real_realpath(path)
            if not swapped["done"] and result == real_realpath(str(safe)):
                swapped["done"] = True
                os.unlink(result)
                os.symlink(str(secret), result)
            return result

        with mock.patch("os.path.realpath", side_effect=swapping_realpath):
            with self.assertRaises(bridge.BridgeError) as ctx2:
                bridge.read_safe_file({"path": str(safe)})
        self.assertEqual(ctx2.exception.code, "FILE_PATH_FORBIDDEN")

    def test_concurrent_toctou_symlink_race_never_leaks_secret(self):
        safe = self.root / "safe.txt"
        safe.write_text("PUBLIC_OK\n", encoding="utf-8")
        secret = self.root / ".env"
        secret.write_text("SECRET_NEVER_LEAK\n", encoding="utf-8")
        target = self.root / "raced.txt"
        target.write_text("PUBLIC_OK\n", encoding="utf-8")
        stop = threading.Event()

        def flipper():
            tmp_link = self.root / ".flip.tmp"
            i = 0
            while not stop.is_set():
                try:
                    if tmp_link.exists() or tmp_link.is_symlink():
                        os.unlink(str(tmp_link))
                    if i % 2 == 0:
                        os.symlink(str(secret), str(tmp_link))
                    else:
                        tmp_link.write_text("PUBLIC_OK\n", encoding="utf-8")
                    os.replace(str(tmp_link), str(target))
                except OSError:
                    pass
                i += 1

        worker = threading.Thread(target=flipper, daemon=True)
        worker.start()
        try:
            for _ in range(120):
                try:
                    res = bridge.read_safe_file({"path": str(target)})
                    self.assertNotIn("SECRET_NEVER_LEAK", res["content"])
                    self.assertEqual(res["content"], "PUBLIC_OK\n")
                except bridge.BridgeError as err:
                    self.assertIn(err.code, ("FILE_PATH_FORBIDDEN", "FILE_NOT_FOUND"))
        finally:
            stop.set()
            worker.join(timeout=5)

    def test_missing_and_directory_rejected(self):
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.read_safe_file({"path": str(self.root / "nope.md")})
        self.assertEqual(ctx.exception.code, "FILE_NOT_FOUND")

        with self.assertRaises(bridge.BridgeError) as ctx2:
            bridge.read_safe_file({"path": str(self.root)})
        self.assertEqual(ctx2.exception.code, "FILE_NOT_REGULAR")

    def test_signed_dispatch_files_read(self):
        doc = self.root / "plan.md"
        doc.write_text("# Plan\n\nAll good.\n", encoding="utf-8")
        now = 1_700_000_000
        node = bridge.Node("mac-mini", SECRET, ["files.read"], bridge.Deliverer("none"), clock=lambda: now)
        task_id = "rt_" + "ab" * 12
        body = json.dumps({
            "eventId": task_id,
            "taskId": task_id,
            "node": "mac-mini",
            "task": "files.read",
            "input": {"path": str(doc)},
            "issuedAt": now * 1000,
        }).encode("utf-8")
        ts = str(now)
        headers = {
            "X-HaiPro-Node": "mac-mini",
            "X-HaiPro-Timestamp": ts,
            "X-HaiPro-Event-Id": task_id,
            "X-HaiPro-Signature": bridge.signature(SECRET, ts, "POST", bridge.DISPATCH_PATH, body),
        }
        status, response = node.dispatch(headers, body, background=False)
        self.assertEqual(status, 200)
        envelope = response["result"]
        payload = json.loads(envelope["payload"])
        self.assertEqual(payload["task"], "files.read")
        self.assertEqual(payload["requestId"], task_id)
        self.assertEqual(payload["result"]["content"], "# Plan\n\nAll good.\n")
        expected_sig = bridge.signature(SECRET, envelope["timestamp"], bridge.RESPONSE_METHOD,
                                        bridge.DISPATCH_PATH, envelope["payload"].encode("utf-8"))
        self.assertEqual(envelope["signature"], expected_sig)


if __name__ == "__main__":
    unittest.main()
