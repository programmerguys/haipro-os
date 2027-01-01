"""HaiPro Local MCP server (flavors/haipro/t3-engine/mcp): protocol, tools, bridge and registration."""

import importlib.util
import io
import json
import os
import pathlib
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import unittest

MCP_DIR = pathlib.Path(__file__).resolve().parents[1] / "t3-engine" / "mcp"


def load(name):
    spec = importlib.util.spec_from_file_location(name, MCP_DIR / (name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


mcp = load("haipro_local_mcp")
register = load("register_mcp")

EXPECTED_TOOLS = {
    "haipro_screen_list", "haipro_screen_snapshot", "haipro_screen_act",
    "haipro_cards_search", "haipro_cards_get", "haipro_cards_upsert", "haipro_facts_list", "haipro_facts_upsert", "haipro_self_os_get",
    "haipro_daily_front", "haipro_inkboard_list", "haipro_pulse_get", "haipro_pulse_set", "haipro_goals_list",
    "haipro_sessions_list", "haipro_sessions_read", "haipro_sessions_send", "haipro_delegate_start", "haipro_delegate_status",
    "haipro_engine_status", "haipro_ota_status",
    "haipro_glasses_status", "haipro_glasses_speak", "haipro_glasses_capture_frame",
    "haipro_glasses_calls_list", "haipro_glasses_calls_read",
    "haipro_device_list", "haipro_device_describe", "haipro_device_invoke",
    "haipro_ambient_config", "haipro_ambient_recent", "haipro_projects_list", "haipro_invoke",
}


class FakeBridge:
    def __init__(self, answers=None, error=None):
        self.requests, self.answers, self.error = [], answers or {}, error

    def call(self, request):
        self.requests.append(request)
        if self.error:
            raise self.error
        return self.answers.get(request["action"], {"ok": request["action"]})


def rpc(server, method, params=None, msg_id=1):
    message = {"jsonrpc": "2.0", "id": msg_id, "method": method}
    if params is not None:
        message["params"] = params
    return server.handle(message)


def call(server, name, arguments=None):
    return rpc(server, "tools/call", {"name": name, "arguments": {} if arguments is None else arguments})


class ProtocolTest(unittest.TestCase):
    def setUp(self):
        self.server = mcp.Server(FakeBridge())

    def test_initialize_negotiates_version(self):
        answer = rpc(self.server, "initialize", {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "t3"}})
        result = answer["result"]
        self.assertEqual(answer["id"], 1)
        self.assertEqual(result["protocolVersion"], "2025-03-26")
        self.assertEqual(result["serverInfo"]["name"], "haipro-local-mcp")
        self.assertEqual(result["capabilities"], {"tools": {"listChanged": False}})
        self.assertIn("instructions", result)
        newest = rpc(self.server, "initialize", {"protocolVersion": "1999-01-01"})["result"]["protocolVersion"]
        self.assertEqual(newest, mcp.PROTOCOL_VERSIONS[0])

    def test_notification_and_ping(self):
        self.assertIsNone(self.server.handle({"jsonrpc": "2.0", "method": "notifications/initialized"}))
        self.assertTrue(self.server.initialized)
        self.assertIsNone(self.server.handle({"jsonrpc": "2.0", "method": "notifications/cancelled", "params": {"requestId": 1}}))
        self.assertEqual(rpc(self.server, "ping", msg_id="p")["result"], {})

    def test_errors(self):
        self.assertEqual(rpc(self.server, "resources/list")["error"]["code"], mcp.METHOD_NOT_FOUND)
        self.assertEqual(self.server.handle({"id": 1, "method": "ping"})["error"]["code"], mcp.INVALID_REQUEST)
        self.assertEqual(self.server.handle({"jsonrpc": "2.0", "id": True, "method": "ping"})["error"]["code"], mcp.INVALID_REQUEST)
        self.assertEqual(self.server.handle("x")["error"]["code"], mcp.INVALID_REQUEST)
        self.assertEqual(rpc(self.server, "tools/call", ["x"])["error"]["code"], mcp.INVALID_PARAMS)

    def test_serve_stream(self):
        lines = [
            json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}}),
            json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}),
            "{broken",
            json.dumps([{"jsonrpc": "2.0", "id": 9, "method": "ping"}]),
            "",
            json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}),
        ]
        stdin = io.BytesIO(("\n".join(lines) + "\n").encode())
        stdout = io.StringIO()
        self.server.serve(stdin, stdout)
        out = [json.loads(line) for line in stdout.getvalue().splitlines()]
        self.assertEqual([m.get("id") for m in out], [1, None, None, 2])
        self.assertEqual(out[1]["error"]["code"], mcp.PARSE_ERROR)
        self.assertEqual(out[2]["error"]["code"], mcp.INVALID_REQUEST)
        self.assertEqual(len(out[3]["result"]["tools"]), len(EXPECTED_TOOLS))


class ToolsTest(unittest.TestCase):
    def setUp(self):
        self.bridge = FakeBridge({"assets/cards/search": {"cards": [{"id": "c1"}], "total": 1}})
        self.server = mcp.Server(self.bridge)

    def test_list_is_complete_and_strict(self):
        tools = rpc(self.server, "tools/list")["result"]["tools"]
        self.assertEqual({t["name"] for t in tools}, EXPECTED_TOOLS)
        for tool in tools:
            schema = tool["inputSchema"]
            self.assertEqual(schema["type"], "object", tool["name"])
            self.assertIs(schema["additionalProperties"], False, tool["name"])
            self.assertTrue(tool["description"])
            for name in schema.get("required", []):
                self.assertIn(name, schema["properties"])
            self.assertNotIn("op", schema["properties"])
            self.assertNotIn("action", schema["properties"])

    def test_call_maps_to_flat_broker_request(self):
        answer = call(self.server, "haipro_cards_search", {"query": "Li", "limit": 5})["result"]
        self.assertFalse(answer["isError"])
        self.assertEqual(answer["structuredContent"], {"cards": [{"id": "c1"}], "total": 1})
        self.assertEqual(json.loads(answer["content"][0]["text"])["total"], 1)
        self.assertEqual(self.bridge.requests[-1], {"op": "haipro", "action": "assets/cards/search", "query": "Li", "limit": 5})

    def test_every_tool_reaches_its_action(self):
        samples = {
            "haipro_screen_list": ({}, "screen/list"),
            "haipro_screen_snapshot": ({"target": "local:bg", "maxElements": 50}, "screen/snapshot"),
            "haipro_cards_get": ({"id": "card-1"}, "assets/cards/get"),
            "haipro_cards_upsert": ({"name": "Li Lei", "tags": ["friend"], "channels": [{"type": "phone", "value": "1"}],
                                    "interaction": {"summary": "met", "at": 1}}, "assets/cards/upsert"),
            "haipro_facts_list": ({"domain": "health"}, "assets/facts/list"),
            "haipro_facts_upsert": ({"domain": "health", "key": "sleep", "value": "7h"}, "assets/facts/upsert"),
            "haipro_daily_front": ({"limit": 3}, "daily/front"),
            "haipro_inkboard_list": ({"query": "plan", "includeArchived": True}, "inkboard/list"),
            "haipro_pulse_get": ({"historyLimit": 0}, "pulse/get"),
            "haipro_pulse_set": ({"mood": "calm", "energy": 4}, "pulse/set"),
            "haipro_goals_list": ({"state": "active"}, "goals/list"),
            "haipro_sessions_list": ({"scope": "local", "limit": 10}, "sessions/list"),
            "haipro_sessions_read": ({"sessionId": "s-1", "limit": 20}, "sessions/read"),
            "haipro_sessions_send": ({"sessionId": "s-1", "text": "hello"}, "sessions/send"),
            "haipro_delegate_start": ({"nodeId": "mac-mini", "title": "Build", "prompt": "run tests"}, "delegate/start"),
            "haipro_delegate_status": ({"taskId": "d-1", "refresh": True}, "delegate/status"),
            "haipro_engine_status": ({"refresh": False}, "engine/status"),
            "haipro_ota_status": ({}, "ota/status"),
        }
        for name, (arguments, action) in samples.items():
            answer = call(self.server, name, arguments)
            self.assertIn("result", answer, name)
            self.assertFalse(answer["result"]["isError"], name)
            request = self.bridge.requests[-1]
            self.assertEqual(request.pop("op"), "haipro")
            self.assertEqual(request.pop("action"), action, name)
            self.assertEqual(request, arguments, name)

    def test_screen_act(self):
        call(self.server, "haipro_screen_act", {"target": "remote:mac-mini", "act": "click", "x": 0.5, "y": 0.25, "button": "right"})
        self.assertEqual(self.bridge.requests[-1], {"op": "haipro", "action": "screen/click", "target": "remote:mac-mini",
                                                    "x": 0.5, "y": 0.25, "button": "right"})
        call(self.server, "haipro_screen_act", {"target": "local:bg", "act": "type", "text": "hi"})
        self.assertEqual(self.bridge.requests[-1]["action"], "screen/type")
        bad = call(self.server, "haipro_screen_act", {"target": "local:bg", "act": "type", "text": "hi", "x": 1})
        self.assertEqual(bad["error"]["code"], mcp.INVALID_PARAMS)
        self.assertEqual(bad["error"]["data"]["field"], "arguments.x")
        self.assertEqual(call(self.server, "haipro_screen_act", {"target": "local:bg", "act": "reboot"})["error"]["code"], mcp.INVALID_PARAMS)

    def test_self_os(self):
        bridge = FakeBridge({"assets/profile/get": {"profile": {"displayName": "Owner"}}, "assets/soul/get": {"text": "soul"}})
        server = mcp.Server(bridge)
        out = call(server, "haipro_self_os_get", {"includeBodies": True})["result"]["structuredContent"]
        self.assertEqual(out, {"profile": {"profile": {"displayName": "Owner"}}, "soul": {"text": "soul"}})
        self.assertEqual(bridge.requests[0], {"op": "haipro", "action": "assets/profile/get", "includeBodies": True})
        call(server, "haipro_self_os_get", {"includeSoul": False})
        self.assertEqual(bridge.requests[-1]["action"], "assets/profile/get")

    def test_broker_errors_pass_through(self):
        server = mcp.Server(FakeBridge(error=mcp.BridgeError("SCREEN_TARGET_INVALID")))
        answer = call(server, "haipro_screen_snapshot", {"target": "local:bg"})["result"]
        self.assertTrue(answer["isError"])
        self.assertEqual(answer["structuredContent"]["error"]["code"], "SCREEN_TARGET_INVALID")

    def test_argument_defence(self):
        cases = [
            ("haipro_cards_get", {}),                                        # required
            ("haipro_cards_get", {"id": "x", "action": "assets/soul/set"}),  # routing key injection
            ("haipro_cards_get", {"id": "x", "op": "rpc"}),
            ("haipro_cards_get", {"id": "../x"}),                            # pattern
            ("haipro_cards_get", {"id": "x\u0000y"}),
            ("haipro_cards_search", {"query": "a", "limit": True}),          # bool is not an integer
            ("haipro_cards_search", {"query": "a", "limit": 1.5}),
            ("haipro_cards_search", {"query": "a", "limit": 0}),
            ("haipro_cards_search", {"query": "x" * 201}),
            ("haipro_cards_search", {"query": ""}),
            ("haipro_screen_snapshot", {"target": "local:bg; reboot"}),
            ("haipro_screen_snapshot", {"target": "remote:"}),
            ("haipro_pulse_set", {"energy": 9}),
            ("haipro_goals_list", {"state": "archived"}),
            ("haipro_cards_upsert", {"channels": [{"type": "phone"}]}),
            ("haipro_cards_upsert", {"tags": "friend"}),
            ("haipro_cards_upsert", {"interaction": {"summary": "x", "extra": 1}}),
            ("haipro_screen_act", {"target": "local:bg", "act": "scroll", "dx": float("nan")}),
        ]
        for name, arguments in cases:
            answer = call(self.server, name, arguments)
            self.assertIn("error", answer, (name, arguments))
            self.assertEqual(answer["error"]["code"], mcp.INVALID_PARAMS, (name, arguments))
            self.assertEqual(answer["error"]["data"]["code"], "ARGUMENT_INVALID")
        self.assertEqual(call(self.server, "haipro_nope")["error"]["data"]["code"], "TOOL_UNKNOWN")
        self.assertEqual(rpc(self.server, "tools/call", {"name": "haipro_ota_status", "arguments": [1]})["error"]["code"], mcp.INVALID_PARAMS)
        self.assertEqual(self.bridge.requests, [], "nothing invalid reaches the Broker")


class BridgeTest(unittest.TestCase):
    def test_answer_parsing(self):
        self.assertEqual(mcp._answer(b'{"ok":true,"result":{"a":1}}'), {"a": 1})
        self.assertEqual(mcp._answer(b'{"ok":true,"result":[1]}'), {"value": [1]})
        with self.assertRaises(mcp.BridgeError) as refused:
            mcp._answer(b'{"ok":false,"message":"ASSET_QUERY_REQUIRED"}')
        self.assertEqual(refused.exception.code, "ASSET_QUERY_REQUIRED")
        with self.assertRaises(mcp.BridgeError) as worded:
            mcp._answer(b'{"ok":false,"message":"Runtime is busy. Please retry later"}')
        self.assertEqual((worded.exception.code, worded.exception.message), ("BROKER_FAILED", "Runtime is busy. Please retry later"))
        with self.assertRaises(mcp.BridgeError) as coded:
            mcp._answer(b'{"ok":false,"message":"slow","code":"rate_limited"}')
        self.assertEqual(coded.exception.code, "BROKER_FAILED")
        for raw in (b"nope", b"[]", b'{"result":1}', b"\xff"):
            with self.assertRaises(mcp.BridgeError) as bad:
                mcp._answer(raw)
            self.assertEqual(bad.exception.code, "BROKER_BAD_RESPONSE")

    def test_command_bridge_uses_argv_and_stdin(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = pathlib.Path(tmp, "broker.py")
            log = pathlib.Path(tmp, "seen.json")
            script.write_text(
                "import json,sys\n"
                "req=json.load(sys.stdin)\n"
                "open(sys.argv[1],'w').write(json.dumps({'req':req,'argv':sys.argv[1:]}))\n"
                "if req['action']=='screen/list': print(json.dumps({'ok':True,'result':{'screens':[]}}))\n"
                "else: print(json.dumps({'ok':False,'message':'SCREEN_TARGET_INVALID'}))\n")
            bridge = mcp.CommandBridge([sys.executable, str(script), str(log), "$(touch pwned)"])
            server = mcp.Server(bridge)
            ok = call(server, "haipro_screen_list")["result"]
            self.assertEqual(ok["structuredContent"], {"screens": []})
            seen = json.loads(log.read_text())
            self.assertEqual(seen["req"], {"op": "haipro", "action": "screen/list"})
            self.assertEqual(seen["argv"][1], "$(touch pwned)")
            self.assertFalse(pathlib.Path("pwned").exists())
            refused = call(server, "haipro_screen_snapshot", {"target": "local:bg"})["result"]
            self.assertTrue(refused["isError"])
            self.assertEqual(refused["structuredContent"]["error"]["code"], "SCREEN_TARGET_INVALID")
        with self.assertRaises(ValueError):
            mcp.CommandBridge("python3 x.py")
        with self.assertRaises(mcp.BridgeError) as missing:
            mcp.CommandBridge(["/nonexistent/bridge"]).call({"op": "haipro", "action": "ota/status"})
        self.assertEqual(missing.exception.code, "BROKER_UNAVAILABLE")
        with self.assertRaises(mcp.BridgeError) as slow:
            mcp.CommandBridge([sys.executable, "-c", "import time; time.sleep(5)"], timeout=0.3).call({})
        self.assertEqual(slow.exception.code, "BROKER_TIMEOUT")

    def test_socket_bridge_unavailable(self):
        with self.assertRaises(mcp.BridgeError) as gone:
            mcp.SocketBridge("haipro-test-no-such-socket-%d" % os.getpid(), timeout=1).call({"op": "haipro"})
        self.assertEqual(gone.exception.code, "BROKER_UNAVAILABLE")
        with self.assertRaises(ValueError):
            mcp.SocketBridge("a\0b")

    @unittest.skipUnless(sys.platform.startswith("linux"), "abstract Unix sockets are Linux-only")
    def test_socket_bridge_round_trip(self):
        name = "haipro-test-%d" % os.getpid()
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        listener.bind("\0" + name)
        listener.listen(1)
        seen = {}

        def broker():
            conn, _ = listener.accept()
            with conn:
                data = b""
                while True:
                    chunk = conn.recv(4096)
                    if not chunk:
                        break
                    data += chunk
                seen["req"] = json.loads(data)
                conn.sendall(b'{"ok":true,"result":{"engine":"agy"}}')

        thread = threading.Thread(target=broker)
        thread.start()
        try:
            out = mcp.SocketBridge(name, timeout=5).call({"op": "haipro", "action": "engine/status"})
        finally:
            thread.join(5)
            listener.close()
        self.assertEqual(out, {"engine": "agy"})
        self.assertEqual(seen["req"], {"op": "haipro", "action": "engine/status"})

    def test_bridge_selection(self):
        args = type("A", (), {"bridge_command": "", "socket": ""})()
        self.assertIsInstance(mcp.bridge_from(args, {}), mcp.SocketBridge)
        self.assertEqual(mcp.bridge_from(args, {"HAIPRO_MCP_SOCKET": "x"}).name, "x")
        self.assertIsInstance(mcp.bridge_from(args, {"HAIPRO_MCP_BRIDGE_COMMAND": '["/bin/true"]'}), mcp.CommandBridge)
        with self.assertRaises(ValueError):
            mcp.bridge_from(args, {"HAIPRO_MCP_BRIDGE_COMMAND": "/bin/true"})


class StdioProcessTest(unittest.TestCase):
    def test_real_process(self):
        with tempfile.TemporaryDirectory() as tmp:
            broker = pathlib.Path(tmp, "broker.py")
            broker.write_text("import json,sys\nreq=json.load(sys.stdin)\n"
                              "print(json.dumps({'ok':True,'result':{'engine':'agy','asked':req['action']}}))\n")
            messages = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}},
                {"jsonrpc": "2.0", "method": "notifications/initialized"},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "haipro_engine_status", "arguments": {}}},
            ]
            done = subprocess.run([sys.executable, "-I", str(MCP_DIR / "haipro_local_mcp.py"),
                                   "--bridge-command", json.dumps([sys.executable, "-I", str(broker)])],
                                  input="".join(json.dumps(m) + "\n" for m in messages).encode(),
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=True)
            out = [json.loads(line) for line in done.stdout.decode().splitlines()]
            self.assertEqual([m["id"] for m in out], [1, 2])
            self.assertEqual(out[1]["result"]["structuredContent"], {"engine": "agy", "asked": "engine/status"})
            listed = subprocess.run([sys.executable, "-I", str(MCP_DIR / "haipro_local_mcp.py"), "--list-tools"],
                                    stdout=subprocess.PIPE, check=True, timeout=30)
            self.assertEqual(set(listed.stdout.decode().split()), EXPECTED_TOOLS)


class RegisterTest(unittest.TestCase):
    def run_main(self, home, *extra):
        return register.main(["--home", home, "--server", "/t3-home/.haipro/mcp/haipro_local_mcp.py", *extra])

    def test_register_and_remove(self):
        with tempfile.TemporaryDirectory() as home:
            codex = pathlib.Path(home, ".codex", "config.toml")
            codex.parent.mkdir()
            codex.write_text('model = "gpt-5.5"\n\n[mcp_servers.other]\ncommand = "x"\n')
            claude = pathlib.Path(home, ".claude.json")
            claude.write_text(json.dumps({"theme": "dark", "mcpServers": {"keep": {"command": "k"}}}))
            self.assertEqual(self.run_main(home), 0)
            expected = {"command": "/usr/bin/python3", "args": ["/t3-home/.haipro/mcp/haipro_local_mcp.py"]}
            standard = pathlib.Path(home, ".haipro", "mcp.json")
            self.assertEqual(json.loads(standard.read_text())["mcpServers"]["haipro-local"], expected)
            data = json.loads(claude.read_text())
            self.assertEqual(data["theme"], "dark")
            self.assertEqual(data["mcpServers"], {"keep": {"command": "k"}, "haipro-local": expected})
            gemini = pathlib.Path(home, ".gemini", "settings.json")
            self.assertEqual(json.loads(gemini.read_text())["mcpServers"]["haipro-local"], expected)
            text = codex.read_text()
            self.assertIn('model = "gpt-5.5"', text)
            self.assertIn("[mcp_servers.other]", text)
            self.assertIn("[mcp_servers.haipro-local]", text)
            self.assertIn('command = "/usr/bin/python3"', text)
            for path in (standard, claude, gemini, codex):
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600, path)
            # Idempotent.
            self.assertEqual(self.run_main(home), 0)
            self.assertEqual(codex.read_text(), text)
            self.assertEqual(codex.read_text().count("[mcp_servers.haipro-local]"), 1)
            # A socket override reaches every target.
            self.assertEqual(self.run_main(home, "--socket", "taku-agent-native"), 0)
            self.assertIn('"--socket", "taku-agent-native"', codex.read_text())
            # Remove: everything else stays.
            self.assertEqual(self.run_main(home, "--remove"), 0)
            self.assertNotIn("haipro-local", codex.read_text())
            self.assertIn("[mcp_servers.other]", codex.read_text())
            self.assertEqual(json.loads(claude.read_text())["mcpServers"], {"keep": {"command": "k"}})

    def test_refusals(self):
        with tempfile.TemporaryDirectory() as home:
            self.assertEqual(register.main(["--home", "relative", "--server", "/x.py"]), 2)
            self.assertEqual(register.main(["--home", home, "--server", '/x".py']), 2)
            self.assertEqual(self.run_main(home, "--name", "Bad Name"), 2)
            self.assertEqual(self.run_main(home, "--socket", "a;b"), 2)
            self.assertEqual(self.run_main(home, "--targets", "vscode"), 2)
            codex = pathlib.Path(home, ".codex", "config.toml")
            codex.parent.mkdir()
            codex.write_text("[mcp_servers.haipro-local]\ncommand = \"mine\"\n")
            self.assertEqual(self.run_main(home, "--targets", "codex"), 2)
            self.assertEqual(codex.read_text(), "[mcp_servers.haipro-local]\ncommand = \"mine\"\n")
            pathlib.Path(home, ".claude.json").write_text("[1]")
            self.assertEqual(self.run_main(home, "--targets", "claude"), 2)


if __name__ == "__main__":
    unittest.main()
