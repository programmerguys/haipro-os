#!/usr/bin/env python3
"""Four-way local acceptance test for self-hosted HaiPro Connect.

Real processes only, all on this machine:

    Java ConnectRelayTransport (the phone broker's own code, via HaiproControl)
      -> Go haipro-connect-server   (control plane + relay, TLS, dev certificate)
      -> Go haipro-connect serve    (desktop daemon + loopback gate, outbound tunnel)
      -> Python haipro-node-bridge.py on 127.0.0.1 (echo task, durable /v1/events queue)

The phone side registers its P-256 key, bootstraps a machine session, sends a
signed /health, dispatches an ``echo`` task and pulls the receipt plus a
connector event through ``remote/events/poll``.

Usage:  python3 flavors/haipro/connect/e2e/four_way.py [--keep]

Needs Go 1.22+, a JDK 17+ (JAVA_HOME, /usr/libexec/java_home or Homebrew
openjdk@21) and Python 3. Everything is created in a temporary directory that
is removed afterwards with shutil.rmtree (``--keep`` leaves it for debugging).
"""
import argparse
import hashlib
import json
import os
import pathlib
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
CONNECT = HERE.parent
REPO = CONNECT.parents[2]
BRIDGE = REPO / "flavors" / "haipro" / "bridge" / "haipro-node-bridge.py"
LAB = REPO / "system" / "assistant" / "broker" / "org" / "agentos" / "lab"
JSON_JAR_SHA256 = "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed"
JSON_JAR_URL = "https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar"
# The broker classes HaiproControl needs, the same set test-haipro-host.sh compiles.
BROKER_SOURCES = [
    "ProactiveCron", "ProactiveEventBus", "ProactiveEventContext", "ProactiveEventJobs", "ProactiveEventSources",
    "DeviceContextGate", "OneTimeCodeFilter", "SensitiveAppPolicy", "ProactiveEventStore", "ProactiveEvents",
    "HaiproStateFile", "WorkItemStore", "HeartbeatEvaluator", "RemoteNodeBridge", "RemoteDelegateManager",
    "SessionDirectory", "ScreenHubManager", "ErrorCodes", "ConnectRelayTransport", "HaiproControl", "LiveOsFamilies",
    "T3EngineManager",
    "T3EngineBackend", "PulseStore", "GoalStore", "PersonalAssetStore", "DailyStore", "PersonalContextInjector",
    "OtaUpdateManager", "OtaSelfTest", "AmbientEventStore", "AmbientEventHub", "SessionAutoTitle", "InkboardStore",
    "ArtifactStore", "ProjectSupervisorStore", "SupervisorPulseScheduler", "BotEventTriggerRouter", "GitHubPoller",
    "PrepareCache", "MemoryContext", "ConversationLanes", "TurnTimings", "RuleBundleRegistry", "InvokeBus",
    "RollbackIndexStore",
]


def log(message):
    print("[four-way] " + message, flush=True)


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def private_dir(path):
    path.mkdir(parents=True, exist_ok=True)
    path.chmod(0o700)
    return path


def private_file(path, text):
    path.write_text(text, encoding="utf-8")
    path.chmod(0o600)
    return path


def find_jdk():
    candidates = [os.environ.get("JAVA_HOME", "")]
    try:
        candidates.append(subprocess.run(["/usr/libexec/java_home", "-v", "17+"], capture_output=True, text=True).stdout.strip())
    except OSError:
        pass
    try:
        prefix = subprocess.run(["brew", "--prefix", "openjdk@21"], capture_output=True, text=True).stdout.strip()
        candidates.append(os.path.join(prefix, "libexec", "openjdk.jdk", "Contents", "Home"))
    except OSError:
        pass
    javac = shutil.which("javac")
    if javac:
        candidates.append(os.path.dirname(os.path.dirname(os.path.realpath(javac))))
    for home in candidates:
        if home and os.access(os.path.join(home, "bin", "javac"), os.X_OK):
            return pathlib.Path(home)
    raise SystemExit("A JDK 17+ is required (set JAVA_HOME).")


def json_jar(work):
    cached = REPO / "out" / "ime-replies-host" / "json-20240303.jar"
    if cached.is_file() and hashlib.sha256(cached.read_bytes()).hexdigest() == JSON_JAR_SHA256:
        return cached
    sys.path.insert(0, str(REPO / "scripts"))
    from download_retry import download  # noqa: E402  (repository helper with retries)
    data = download(JSON_JAR_URL)
    if hashlib.sha256(data).hexdigest() != JSON_JAR_SHA256:
        raise SystemExit("org.json jar digest mismatch")
    path = work / "json-20240303.jar"
    path.write_bytes(data)
    return path


class Processes:
    def __init__(self, work):
        self.work = work
        self.running = []

    def start(self, name, argv, env=None):
        out = open(self.work / (name + ".out"), "wb")
        proc = subprocess.Popen(argv, stdout=out, stderr=subprocess.STDOUT, env=env, cwd=self.work)
        self.running.append((name, proc, out))
        return proc

    def stop(self):
        for name, proc, out in reversed(self.running):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
            out.close()

    def tail(self, name, lines=30):
        path = self.work / (name + ".out")
        if path.exists():
            return "\n".join(path.read_text(errors="replace").splitlines()[-lines:])
        return ""


def run(argv, env=None, cwd=None):
    result = subprocess.run(argv, capture_output=True, text=True, env=env, cwd=cwd)
    if result.returncode != 0:
        raise RuntimeError("{} failed ({}):\n{}{}".format(" ".join(map(str, argv[:3])), result.returncode, result.stdout, result.stderr))
    return result.stdout


def wait_for(what, check, timeout=20.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        try:
            value = check()
            if value:
                return value
        except Exception as error:  # noqa: BLE001  (diagnostics only)
            last = error
        time.sleep(0.2)
    raise RuntimeError("timed out waiting for {} ({})".format(what, last))


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--keep", action="store_true", help="keep the temporary directory")
    args = parser.parse_args()
    work = pathlib.Path(tempfile.mkdtemp(prefix="haipro-connect-e2e-"))
    work.chmod(0o700)
    procs = Processes(work)
    ok = False
    try:
        bin_dir = private_dir(work / "bin")
        log("building Go binaries")
        for name in ("haipro-connect-server", "haipro-connect"):
            run(["go", "build", "-o", str(bin_dir / name), "./cmd/" + name], cwd=CONNECT)
        server_bin, daemon_bin = str(bin_dir / "haipro-connect-server"), str(bin_dir / "haipro-connect")

        server_port, bridge_port = free_port(), free_port()
        public_url = "https://localhost:{}".format(server_port)
        state = private_dir(work / "server-state")
        token_file = work / "account.token"
        log("creating an owner account (token written 0600, never printed)")
        run([server_bin, "account", "create", "-state-dir", str(state), "-name", "owner", "-token-file", str(token_file)])
        log("starting haipro-connect-server on " + public_url)
        procs.start("server", [server_bin, "serve", "-state-dir", str(state), "-public-url", public_url,
                               "-listen", "127.0.0.1:{}".format(server_port), "-tls-self-signed"])
        cert = state / "dev-tls-cert.pem"
        wait_for("server certificate", cert.exists)
        tls = ssl.create_default_context(cafile=str(cert))
        health = wait_for("server /healthz", lambda: json.load(urllib.request.urlopen(public_url + "/healthz", context=tls, timeout=2)))
        log("server healthy: tunnelOrigin " + health["tunnelOrigin"])

        log("starting haipro-node-bridge.py on 127.0.0.1:{}".format(bridge_port))
        secret_file = private_file(work / "node.secret", secrets.token_hex(32) + "\n")
        bridge_state = private_dir(work / "bridge-state")
        bridge_base = [sys.executable, str(BRIDGE), "--node-id", "mac", "--secret-file", str(secret_file)]
        procs.start("bridge", bridge_base + ["serve", "--port", str(bridge_port), "--tasks", "echo,system.status",
                                             "--state-dir", str(bridge_state)])
        wait_for("bridge /health", lambda: urllib.request.urlopen("http://127.0.0.1:{}/health".format(bridge_port), timeout=2).status == 200)

        daemon_dir = private_dir(work / "daemon")
        daemon_env = dict(os.environ, HAIPRO_CONNECT_DIR=str(daemon_dir))
        log("daemon keygen + register + targets")
        run([daemon_bin, "keygen"], env=daemon_env)
        registered = json.loads(run([daemon_bin, "register", "-server", public_url, "-account-token-file", str(token_file),
                                     "-ca-file", str(cert), "-name", "e2e-mac"], env=daemon_env))
        machine_id = registered["machineId"]
        run([daemon_bin, "targets", "add", "haipro", "http://127.0.0.1:{}".format(bridge_port)], env=daemon_env)
        run([daemon_bin, "targets", "check"], env=daemon_env)
        procs.start("daemon", [daemon_bin, "serve"], env=daemon_env)

        def online():
            status = json.loads(run([daemon_bin, "status", "-account-token-file", str(token_file)], env=daemon_env))
            view = status.get("serverView", {}).get("machine", {})
            return status if status.get("daemon", {}).get("state") == "connected" and view.get("online") else None
        status = wait_for("daemon tunnel online", online)
        log("machine {} online, targets {}".format(machine_id, status["serverView"]["machine"]["targets"]))

        log("emitting a connector event on the Mac side (bridge emit CLI)")
        run(bridge_base + ["emit", "--topic", "github.pr", "--summary", "four-way connector event", "--data", '{"number": 6}',
                           "--bridge-url", "http://127.0.0.1:{}".format(bridge_port)])

        log("compiling the phone broker classes + driver")
        jdk = find_jdk()
        jar = json_jar(work)
        classes = private_dir(work / "classes")
        sources = [str(LAB / (name + ".java")) for name in BROKER_SOURCES]
        sources += [str(REPO / "system" / "assistant" / "src" / "org" / "agentos" / "assistant" / "CalendarEventWindow.java"),
                    str(HERE / "BrokerHostStubs.java"), str(HERE / "ConnectFourWayE2E.java")]
        run([str(jdk / "bin" / "javac"), "--release", "17", "-nowarn", "-cp", str(jar), "-d", str(classes)] + sources)
        java_work = private_dir(work / "phone")
        log("running the Java phone driver")
        result = subprocess.run([str(jdk / "bin" / "java"), "-cp", "{}:{}".format(classes, jar), "org.agentos.lab.ConnectFourWayE2E",
                                 str(java_work), public_url, machine_id, str(cert), str(token_file), str(secret_file)],
                                capture_output=True, text=True, timeout=120)
        sys.stderr.write(result.stderr)
        if result.returncode != 0:
            raise RuntimeError("Java driver failed:\n" + result.stdout)
        summary = json.loads(result.stdout.strip().splitlines()[-1])
        time.sleep(1.5)  # The daemon persists its request counter at most once a second.
        daemon_status = json.loads(run([daemon_bin, "status"], env=daemon_env))["daemon"]
        for leaked in (token_file.read_text().strip(), secret_file.read_text().strip()):
            for name in ("server", "daemon", "bridge"):
                if leaked in (work / (name + ".out")).read_text(errors="replace"):
                    raise RuntimeError("a secret appeared in the {} log".format(name))
        log("PASS: Java -> Go server -> Go daemon -> Python bridge")
        print(json.dumps({"ok": True, "machineId": machine_id, "clientKeyId": summary["clientKeyId"], "taskId": summary["taskId"],
                          "eventsAccepted": summary["accepted"], "cursor": summary["cursor"],
                          "daemonRequests": daemon_status["requests"], "bridgeHealth": summary["health"].get("tasks")}, indent=2))
        ok = True
    except Exception as error:  # noqa: BLE001
        log("FAIL: {}".format(error))
        for name in ("server", "daemon", "bridge"):
            print("---- {} log ----\n{}".format(name, procs.tail(name)), file=sys.stderr)
    finally:
        procs.stop()
        if args.keep:
            log("kept " + str(work))
        else:
            shutil.rmtree(work, ignore_errors=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
