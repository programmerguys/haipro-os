# SPDX-License-Identifier: Apache-2.0
"""HaiPro OTA tools: signing (HMAC vector shared with HaiproOtaTest.java, Ed25519 via openssl), publish,
tamper and SHA-256 refusals, the read-only server, ota.apply push through a real bridge and the phone's
ota.report coming back to ota-push --wait."""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
import pathlib
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

OTA = pathlib.Path(__file__).resolve().parents[1] / "ota"
sys.path.insert(0, str(OTA))
import otalib  # noqa: E402

HEX = "0123456789abcdef"
SECRET = HEX + HEX  # Test-only; the same value as HaiproOtaTest.java.
VECTOR_PAYLOAD = '{"schema":"haipro.ota-manifest/1","vector":1}'
VECTOR_HMAC = "d268fced64cc11bc2af0aeb50bac1ae1b746706f3ebbf13140093a25ba5899f7"
VECTOR_KEY_ID = "hmac:3eb1bd439947eb76"


def load(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), OTA / (name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


publisher = load("ota-publish")
serve = load("ota-serve")
push = load("ota-push")


def write_secret(path, value=SECRET, mode=0o600):
    path.write_text(value + "\n", encoding="utf-8")
    os.chmod(path, mode)
    return path


class Fixture(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = pathlib.Path(temp.name)
        self.key = write_secret(self.dir / "ota.key")
        self.build = self.dir / "build"
        self.build.mkdir()
        (self.build / "task-broker.jar").write_bytes(b"broker-v2")
        (self.build / "AgentOSAssistant.apk").write_bytes(b"assistant-v2")
        self.out = self.dir / "out"

    def publish(self, *extra, key=None):
        args = ["--signing-key", str(key or self.key), "--out-dir", str(self.out), "--git-sha", "abcdef1234567",
                "--created-at", "1800000000", "--broker", str(self.build / "task-broker.jar"),
                "--assistant-apk", str(self.build / "AgentOSAssistant.apk"), *extra]
        with contextlib.redirect_stdout(io.StringIO()):
            return publisher.main(args)

    def manifest(self):
        return json.loads((self.out / "manifest.json").read_text(encoding="utf-8"))


class SigningTest(Fixture):
    def test_shared_hmac_vector(self):
        import hmac
        self.assertEqual(hmac.new(SECRET.encode(), VECTOR_PAYLOAD.encode(), hashlib.sha256).hexdigest(), VECTOR_HMAC)
        self.assertEqual(otalib.key_id(otalib.ALG_HMAC, self.key), VECTOR_KEY_ID)

    def test_publish_signs_and_copies(self):
        self.assertEqual(self.publish("--base-url", "https://ota.example.org/haipro/"), 0)
        envelope = self.manifest()
        self.assertEqual(envelope["signature"]["keyId"], VECTOR_KEY_ID)
        payload = otalib.verify(envelope, otalib.ALG_HMAC, self.key)
        self.assertEqual(payload["baseUrl"], "https://ota.example.org/haipro")
        self.assertEqual(set(payload["artifacts"]), {"broker", "assistant"})
        broker = payload["artifacts"]["broker"]
        self.assertEqual(broker, {"file": "agentos-task-broker.jar", "sha256": hashlib.sha256(b"broker-v2").hexdigest(), "size": 9})
        self.assertEqual(payload["artifacts"]["assistant"]["package"], "org.agentos.assistant")
        self.assertEqual((self.out / "agentos-task-broker.jar").read_bytes(), b"broker-v2")
        otalib.check_artifacts(payload, self.out)
        self.assertFalse([p for p in self.out.iterdir() if p.name.startswith(".")], "no temp files left")
        self.assertNotIn(SECRET, (self.out / "manifest.json").read_text())

    def test_tampered_manifest_refused(self):
        self.publish()
        envelope = self.manifest()
        payload = json.loads(envelope["payload"])
        payload["artifacts"]["broker"]["sha256"] = "0" * 64
        envelope["payload"] = json.dumps(payload, separators=(",", ":"))
        with self.assertRaises(otalib.OtaError) as raised:
            otalib.verify(envelope, otalib.ALG_HMAC, self.key)
        self.assertEqual(raised.exception.code, "SIGNATURE_INVALID")

    def test_other_key_and_algorithm_refused(self):
        self.publish()
        other = write_secret(self.dir / "other.key", "f" * 64)
        with self.assertRaises(otalib.OtaError) as raised:
            otalib.verify(self.manifest(), otalib.ALG_HMAC, other)
        self.assertEqual(raised.exception.code, "KEY_MISMATCH")
        with self.assertRaises(otalib.OtaError) as raised:
            otalib.verify(self.manifest(), otalib.ALG_ED25519, self.key, public_key="AAAA")
        self.assertEqual(raised.exception.code, "SIGNATURE_ALG_MISMATCH")

    def test_sha_mismatch_detected(self):
        self.publish()
        (self.out / "AgentOSAssistant.apk").write_bytes(b"assistant-vX")
        with contextlib.redirect_stderr(io.StringIO()) as err:
            code = publisher.main(["verify", "--manifest", str(self.out / "manifest.json"), "--signing-key", str(self.key), "--dir", str(self.out)])
        self.assertEqual(code, 2)
        self.assertIn("SHA256_MISMATCH:assistant", err.getvalue())

    def test_verify_without_key_explains(self):
        self.publish()
        manifest = str(self.out / "manifest.json")
        for argv, needle in (
                (["verify", "--manifest", manifest], "--signing-key KEY"),
                (["verify", "--manifest", manifest, "--public-key", "AAAA"], "HMAC-signed"),
                (["verify", "--manifest", str(self.out / "missing.json"), "--signing-key", str(self.key)], "cannot read manifest"),
        ):
            with contextlib.redirect_stderr(io.StringIO()) as err:
                code = publisher.main(argv)
            self.assertEqual(code, 2, argv)
            self.assertIn(needle, err.getvalue())
            self.assertNotIn("Traceback", err.getvalue())
        (self.out / "broken.json").write_text("{broken", encoding="utf-8")
        with contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(publisher.main(["verify", "--manifest", str(self.out / "broken.json"), "--signing-key", str(self.key)]), 2)
        self.assertIn("not JSON", err.getvalue())

    def test_key_hygiene(self):
        weak = write_secret(self.dir / "weak.key", "short")
        loose = write_secret(self.dir / "loose.key", mode=0o640)
        for key, code in ((weak, "SECRET_WEAK"), (loose, "SECRET_PERMISSIONS")):
            with contextlib.redirect_stderr(io.StringIO()) as err:
                self.assertEqual(self.publish(key=key), 2)
            self.assertIn(code, err.getvalue())
        self.assertFalse((self.out / "manifest.json").exists(), "nothing published with a bad key")
        generated = self.dir / "keys" / "new.key"
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(publisher.main(["gen-key", "--alg", "hmac-sha256", "--out", str(generated)]), 0)
        self.assertEqual(stat.S_IMODE(generated.stat().st_mode), 0o600)
        with contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(publisher.main(["gen-key", "--alg", "hmac-sha256", "--out", str(generated)]), 2)
        self.assertIn("KEY_EXISTS", err.getvalue())

    def test_payload_rules(self):
        artifact = {"file": "agentos-task-broker.jar", "sha256": "a" * 64, "size": 1}
        for bad, code in (({"broker": dict(artifact, file="../x")}, "MANIFEST_ARTIFACT_INVALID"),
                          ({"broker": dict(artifact, url="https://evil.example.com/x")}, "MANIFEST_ARTIFACT_INVALID"),
                          ({"assistant": dict(artifact, package="com.example.evil")}, "MANIFEST_PACKAGE_INVALID"),
                          ({"kernel": artifact}, "MANIFEST_COMPONENT_INVALID"), ({}, "MANIFEST_EMPTY")):
            with self.assertRaises(otalib.OtaError) as raised:
                otalib.build_payload("abcdef1", "v", 1, None, bad)
            self.assertEqual(raised.exception.code, code)
        for url in ("ftp://ota.example.org", "https://user:pw" + "@ota.example.org", "https://ota.example.org/?t=1"):
            with self.assertRaises(otalib.OtaError):
                otalib.validate_base_url(url)

    @unittest.skipUnless(otalib.openssl_binary(), "openssl with Ed25519 not available")
    def test_ed25519(self):
        key = self.dir / "ed.pem"
        with contextlib.redirect_stdout(io.StringIO()):
            publisher.main(["gen-key", "--alg", "ed25519", "--out", str(key)])
        self.assertEqual(self.publish(key=key), 0)
        envelope = self.manifest()
        self.assertEqual(envelope["signature"]["alg"], "ed25519")
        import base64
        public = base64.b64encode(otalib.ed25519_public_der(key)).decode()
        otalib.verify(envelope, otalib.ALG_ED25519, public_key=public)
        envelope["payload"] = envelope["payload"].replace("abcdef1234567", "abcdef1234568")
        with self.assertRaises(otalib.OtaError):
            otalib.verify(envelope, otalib.ALG_ED25519, public_key=public)
        with contextlib.redirect_stdout(io.StringIO()) as out:
            publisher.main(["public-key", "--signing-key", str(key)])
        printed = json.loads(out.getvalue())
        self.assertEqual(printed["otaConfig"], {"alg": "ed25519", "publicKey": public})
        self.assertNotIn("PRIVATE", out.getvalue())


class ServeTest(Fixture):
    def start(self):
        self.publish()
        server = serve.build_server(self.out, "127.0.0.1", 0)
        server.RequestHandlerClass.log_message = lambda *args: None
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return "http://127.0.0.1:{}".format(server.server_address[1])

    def status(self, url, method="GET"):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, method=method), timeout=5) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            error.close()
            return error.code, b""

    def test_serves_manifest_and_named_files_only(self):
        base = self.start()
        code, body = self.status(base + "/manifest.json")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body), self.manifest())
        self.assertEqual(self.status(base + "/agentos-task-broker.jar"), (200, b"broker-v2"))
        (self.out / "notes.txt").write_text("private")
        os.symlink(str(self.key), str(self.out / "TakuAgent.apk"))
        for path in ("/notes.txt", "/", "/../ota.key", "/%2e%2e/ota.key", "/TakuAgent.apk", "/manifest.json?x=1", "/a/b"):
            self.assertEqual(self.status(base + path)[0], 404, path)
        self.assertEqual(self.status(base + "/manifest.json", "POST")[0], 405)
        self.assertEqual(self.status(base + "/agentos-task-broker.jar", "HEAD")[0], 200)

    def test_default_bind_is_loopback(self):
        self.publish()
        server = serve.build_server(self.out, port=0)
        self.addCleanup(server.server_close)
        self.assertEqual(server.server_address[0], "127.0.0.1")
        with self.assertRaises(otalib.OtaError):
            serve.build_server(self.dir, port=0)


class PushTest(Fixture):
    def bridge_node(self):
        bridge = otalib.load_bridge()
        queue = bridge.EventQueue(self.dir / "state" / "events.sqlite3")
        self.addCleanup(queue.close)
        node = bridge.Node("mac-mini", SECRET.encode(), ["echo", "ota.report"], bridge.Deliverer("queue"), queue=queue,
                           ota_reports_dir=str(self.dir / "state" / "ota-reports"))
        server = bridge.http.server.ThreadingHTTPServer(("127.0.0.1", 0), bridge.make_handler(node))
        server.RequestHandlerClass.log_message = lambda *args: None
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return bridge, node, queue, "http://127.0.0.1:{}".format(server.server_address[1])

    def test_push_queues_signed_event_and_waits_for_report(self):
        self.publish()
        bridge, node, queue, url = self.bridge_node()
        data = push.event_data("req-00000001", manifest=self.manifest(), components=["broker"])
        self.assertIn("seq 1", push.push(bridge, "mac-mini", SECRET.encode(), data, url))
        rows, _ = queue.page(0, 10)
        event = json.loads(rows[0][1])
        self.assertEqual((event["topic"], event["eventId"], event["kind"]), ("ota.apply", "evt-ota-req-00000001", "event"))
        self.assertEqual(event["data"]["manifest"], self.manifest())
        self.assertEqual(event["data"]["components"], ["broker"])
        # Pushing the same request again is one event (idempotent retries).
        self.assertIn("duplicate", push.push(bridge, "mac-mini", SECRET.encode(), data, url))

        # The phone answers with a signed ota.report dispatch; the bridge writes the report file.
        body = json.dumps({"eventId": "rt_" + "0" * 24, "taskId": "rt_" + "0" * 24, "node": "mac-mini", "task": "ota.report",
                           "input": {"requestId": "req-00000001", "state": "succeeded", "gitSha": "abcdef1234567", "rolledBack": False,
                                     "durationMs": 4200, "secretish": "dropped"}}).encode()
        timestamp = str(int(__import__("time").time()))
        headers = {"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": timestamp,
                   "X-HaiPro-Signature": bridge.signature(SECRET.encode(), timestamp, "POST", bridge.DISPATCH_PATH, body)}
        self.assertEqual(node.dispatch(headers, body, background=False)[0], 202)
        report_file = self.dir / "state" / "ota-reports" / "req-00000001.json"
        self.assertEqual(stat.S_IMODE(report_file.stat().st_mode), 0o600)
        report = push.wait_for_report(self.dir / "state" / "ota-reports", "req-00000001", 1)
        self.assertEqual((report["state"], report["durationMs"]), ("succeeded", 4200))
        self.assertNotIn("secretish", report)
        self.assertIsNone(push.wait_for_report(self.dir / "state" / "ota-reports", "req-missing0", 0))

    def test_report_task_validates(self):
        bridge, node, _, _ = self.bridge_node()
        with self.assertRaises(bridge.BridgeError):
            bridge.task_ota_report(node.config, {"requestId": "../../x", "state": "succeeded"})
        with self.assertRaises(bridge.BridgeError):
            bridge.task_ota_report(node.config, {"requestId": "req-00000001", "state": "pwned"})
        with self.assertRaises(bridge.BridgeError):
            bridge.task_ota_report({}, {"requestId": "req-00000001", "state": "failed"})

    def test_event_data_rules(self):
        self.publish()
        for kwargs, code in (({}, "SOURCE_REQUIRED"), ({"manifest_url": "https://x.example.org/m.json", "manifest": {}}, "SOURCE_REQUIRED"),
                             ({"manifest_url": "https://x.example.org/m.txt"}, "MANIFEST_URL_INVALID"),
                             ({"manifest": {"schema": "other"}}, "MANIFEST_INVALID"),
                             ({"manifest_url": "https://x.example.org/m.json", "components": ["kernel"]}, "COMPONENTS_INVALID")):
            with self.assertRaises(otalib.OtaError) as raised:
                push.event_data("req-00000001", **kwargs)
            self.assertEqual(raised.exception.code, code)
        with self.assertRaises(otalib.OtaError):
            push.event_data("bad", manifest_url="https://x.example.org/m.json")

    def test_adb_delivery_command(self):
        self.publish()
        bridge = otalib.load_bridge()
        calls = []

        class Done:
            returncode, stdout, stderr = 0, "Result: Bundle[{}]", ""
        push.push(bridge, "mac-mini", SECRET.encode(), push.event_data("req-00000002", manifest_url="https://ota.example.org/manifest.json"),
                  adb=True, adb_serial="test-serial", runner=lambda argv, **kw: calls.append(argv) or Done())
        self.assertEqual(calls[0][:3], ["adb", "-s", "test-serial"])
        self.assertIn("remote/ingest", calls[0][-1])
        self.assertIn("ota.apply", calls[0][-1])


if __name__ == "__main__":
    unittest.main()
