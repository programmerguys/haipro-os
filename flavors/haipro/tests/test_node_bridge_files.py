"""Host tests for the Mac bridge controlled read-only files.read task."""
import base64
import importlib.util
import json
import os
import pathlib
import tempfile
import unittest

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_files", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

SECRET = b"0123456789abcdef0123456789abcdef"


class FilesReadTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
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
            "/etc/shadow",
        ]
        for path in forbidden:
            self.assertTrue(bridge.is_sensitive_file_path(path), f"expected sensitive: {path}")
            with self.assertRaises(bridge.BridgeError) as ctx:
                bridge.read_safe_file({"path": path})
            self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")

        # Symlink to .env must be blocked after realpath resolution
        env_file = self.root / ".env"
        env_file.write_text("SECRET=123\n", encoding="utf-8")
        link = self.root / "readme.md"
        os.symlink(str(env_file), str(link))
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.read_safe_file({"path": str(link)})
        self.assertEqual(ctx.exception.code, "FILE_PATH_FORBIDDEN")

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
