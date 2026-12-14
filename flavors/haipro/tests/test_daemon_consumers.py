# SPDX-License-Identifier: Apache-2.0
"""Static service ownership and Go worker provenance. Never runs an image or planner."""
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "flavors/haipro"))
from liveos.verify_daemon import HOTCUT, SHIP, inspect_daemon_consumers  # noqa: E402


class DaemonConsumersTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def write(self, path, content):
        path = self.root / path
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def inspect(self):
        result = inspect_daemon_consumers(self.root)
        self.assertFalse(result["hot"])
        self.assertIn("DEVICE_CUTOVER_UNVERIFIED", result["blockers"])
        return result

    def image(self, *, boot=True, mux="", supervisor="run", product=True):
        for source in ("cmd/broker-mux/main.go", "cmd/haipro-supervisor/main.go",
                       "supervisor/supervisor.go", "worker/worker.go"):
            path = f"{HOTCUT}/{source}"
            self.write(path, (ROOT / path).read_text())
        # service names intentionally differ from binary and Soong module names.
        self.write("Android.bp", '''
cc_prebuilt_binary {
    name: "mux-bin",
    stem: "broker-mux",
    init_rc: ["image/runtime/pair.rc"],
}
cc_prebuilt_binary {
    name: "haipro-supervisor",
}
''')
        self.write("image/taku-core.mk", ("PRODUCT_PACKAGES" if product else "PRODUCT_PACKAGES_DEBUG")
                   + " += mux-bin haipro-supervisor\n")
        self.write("image/runtime/pair.rc", f"""
service ingress /system_ext/bin/broker-mux {mux}
    disabled
service watcher /system_ext/bin/haipro-supervisor {supervisor}
    disabled
on boot
    start ingress
""" + ("    start watcher\n" if boot else ""))

    def plan(self, go, *, slot="b", push=True):
        self.write(SHIP, '''
raise AssertionError("Never execute inspected source")
steps = [
    {"step":"build_hotcut_worker_arm64", "cwd":"flavors/haipro/hotcut",
            "cmd":["go", "build", "-o", str(d / "worker"), "./cmd/renamed"]},
    {"step":"sign_hotcut_worker_slot", "cwd":"flavors/haipro/hotcut", "cmd":["go", "run", "./cmd/haipro-supervisor", "sign",
                                             "-slot-dir", str(d), "-payload", "worker"]},
    {"step":"push_hotcut_worker_slot", "cmd":[*adb, "push", str(d / "worker"), str(d / "manifest.json"),
                                             str(d / "manifest.sig"), "/data/haipro/slots/b/"]},
    {"step":"supervisor_deploy_slot", "cmd":[*adb, "shell", "haipro-supervisor", "deploy", "-slot", "SLOT"]},
]
'''.replace("SLOT", slot).replace("manifest.sig", "manifest.sig" if push else "wrong.sig"))
        self.write(f"{HOTCUT}/cmd/renamed/main.go", go)

    CANDIDATE = '''package main
import "example/hotcut/worker"
func main() { worker.Run(worker.Options{OnData: dispatch}) }
'''

    def test_current_product_and_sources(self):
        result = inspect_daemon_consumers(ROOT)
        self.assertEqual("unwired", result["status"])
        self.assertTrue(result["direct_broker"])
        self.assertEqual("echo", result["workers"][0]["kind"])
        self.assertTrue(result["workers"][0]["planned_slot_match"])
        self.assertIn("REFERENCE_ECHO_WORKER", result["blockers"])
        for path in ("Android.bp", "image/taku-core.mk", "image/runtime/taku-runtime.rc",
                     "image/runtime/start", SHIP, f"{HOTCUT}/cmd/hotcut-echo-worker/main.go"):
            self.assertTrue(any(ref.startswith(path + ":") for ref in result["evidence"]), path)
        for ref in result["evidence"]:
            path, line = ref.rsplit(":", 1)
            self.assertTrue((ROOT / path).read_text().splitlines()[int(line) - 1].strip(), ref)

    def test_missing_tree_or_malformed_plan_is_unresolved(self):
        self.write(SHIP, "steps = [")
        self.assertEqual("unknown", self.inspect()["status"])
        self.assertIn("WORKER_TARGET_UNRESOLVED", self.inspect()["blockers"])

    def test_unselected_debug_rc_and_source_mentions_are_inert(self):
        self.image(product=False)
        self.write("image/runtime/taku-runtime.rc", "service watcher /system_ext/bin/haipro-supervisor run\n")
        self.write(SHIP, '# go build ./cmd/hotcut-echo-worker\n')
        result = self.inspect()
        self.assertEqual([], result["packaged"])
        self.assertEqual([], result["services"])
        self.assertEqual([], result["workers"])

    def test_packaging_is_not_activation(self):
        for kwargs in (dict(boot=False), dict(supervisor="status")):
            with self.subTest(**kwargs):
                self.image(**kwargs)
                result = self.inspect()
                self.assertEqual(["broker-mux", "haipro-supervisor"], result["packaged"])
                self.assertEqual("packaged_only", result["status"])
                self.assertIn("HAIPRO_SUPERVISOR_NOT_STARTED", result["blockers"])

    def test_renamed_echo_is_still_echo(self):
        self.image()
        self.plan('package main\nimport "example/hotcut/internal/echo"\nfunc main() { echo.Start() }')
        self.assertEqual("echo_only", self.inspect()["status"])

    def test_unknown_go_target_is_not_a_consumer(self):
        self.image()
        self.plan('package main\n// import "example/hotcut/worker"\nfunc main() { /*worker.Run(OnData: fake)*/ }')
        self.assertEqual("unknown", self.inspect()["status"])
        self.assertIn("WORKER_IMPLEMENTATION_UNKNOWN", self.inspect()["blockers"])

    def test_sdk_worker_and_running_residents_are_still_unverified(self):
        self.image()
        self.plan(self.CANDIDATE)
        self.assertEqual("wired_unverified", self.inspect()["status"])

    def test_mismatched_control_socket(self):
        self.image(mux="-control /different.sock")
        self.plan(self.CANDIDATE)
        self.assertIn("MUX_CONTROL_MISMATCH", self.inspect()["blockers"])
        self.assertEqual("unknown", self.inspect()["status"])

    def test_worker_sdk_without_supervisor_payload_launch(self):
        self.image()
        self.plan(self.CANDIDATE)
        self.write(f"{HOTCUT}/supervisor/supervisor.go", "// exec.Command(payload, man.Args...)\n")
        result = self.inspect()
        self.assertIn("WORKER_TRANSPORT_UNPROVEN", result["blockers"])
        self.assertEqual("unknown", result["status"])

    def test_sdk_and_direct_init_do_not_establish_broker_handoff(self):
        self.image()
        self.plan(self.CANDIDATE)
        path = "image/runtime/pair.rc"
        self.write(path, (self.root / path).read_text() +
                   "\nservice taku_broker /system/bin/app_process /system/bin org.agentos.lab.TaskBroker\n")
        result = self.inspect()
        self.assertIn("BROKER_DIRECT_INIT", result["blockers"])
        self.assertEqual("unknown", result["status"])

    def test_wrong_slot_root_slot_name_or_missing_signature(self):
        for supervisor, slot, push in (("run -slots /elsewhere", "b", True),
                                       ("run", "a", True), ("run", "b", False)):
            with self.subTest(supervisor=supervisor, slot=slot, push=push):
                self.image(supervisor=supervisor)
                self.plan(self.CANDIDATE, slot=slot, push=push)
                self.assertIn("WORKER_SLOT_UNPROVEN", self.inspect()["blockers"])
                self.assertEqual("unknown", self.inspect()["status"])


if __name__ == "__main__":
    unittest.main()
