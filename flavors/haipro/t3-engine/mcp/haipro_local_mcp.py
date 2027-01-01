#!/usr/bin/env python3
"""HaiPro Local MCP server: the phone's own Android and Broker capabilities as standard MCP tools.

A dependency-free Model Context Protocol server (JSON-RPC 2.0 over stdio, one JSON message per line)
for the T3 Engine that runs inside the phone's Ubuntu chroot. Each tool maps to one Broker `haipro`
action and is answered by the Broker over its native socket, so the T3 agents reach the same screen
hub, personal memory, daily paper, ink boards, pulse, goals, conversation desk, delegation, engine
switch and OTA state the phone's own assistant uses, behind the same validation.

Bridge (how a call reaches the Broker), first match wins:

* ``--bridge-command '["/path/to/prog", "arg"]'`` or ``HAIPRO_MCP_BRIDGE_COMMAND``: a JSON argv list.
  The request JSON goes to the program's stdin; it prints the Broker's answer JSON. No shell is used.
* ``--socket NAME`` or ``HAIPRO_MCP_SOCKET`` (default ``taku-agent-native``): the Broker's abstract
  Unix socket. The chroot shares the phone's network namespace, so the abstract name is reachable;
  the Broker admits root, system and shell callers only.

Every argument is checked against the tool's JSON Schema before anything is sent (unknown fields,
wrong types, out-of-range numbers and oversize strings are refused), and the Broker validates again.
Broker refusals come back as tool results with ``isError: true`` and the Broker's stable code.
Python 3.8+ standard library only (the chroot ships Python 3.12).
"""

import argparse
import json
import os
import socket
import subprocess
import sys

SERVER_NAME = "haipro-local-mcp"
SERVER_VERSION = "1.0.0"
PROTOCOL_VERSIONS = ("2025-06-18", "2025-03-26", "2024-11-05")
DEFAULT_SOCKET = "taku-agent-native"
MAX_RESPONSE = 8 * 1024 * 1024
MAX_LINE = 4 * 1024 * 1024
BRIDGE_TIMEOUT = 50.0

PARSE_ERROR, INVALID_REQUEST, METHOD_NOT_FOUND, INVALID_PARAMS, INTERNAL_ERROR = -32700, -32600, -32601, -32602, -32603

INSTRUCTIONS = (
    "Tools of the owner's HaiPro phone. Read before you write: search cards before upserting one, "
    "read a session before sending to it. screen_act changes what is on a real screen; describe the "
    "step first. Errors carry the phone's stable code (for example SCREEN_TARGET_INVALID)."
)


# ---- schema helpers ---------------------------------------------------------------------------------

def s(max_len=200, min_len=0, **extra):
    out = {"type": "string", "maxLength": max_len}
    if min_len:
        out["minLength"] = min_len
    out.update(extra)
    return out


def i(minimum, maximum, **extra):
    out = {"type": "integer", "minimum": minimum, "maximum": maximum}
    out.update(extra)
    return out


def b(**extra):
    out = {"type": "boolean"}
    out.update(extra)
    return out


def obj(properties=None, required=(), description=None):
    out = {"type": "object", "properties": properties or {}, "additionalProperties": False}
    if required:
        out["required"] = list(required)
    if description:
        out["description"] = description
    return out


TARGET = s(80, 1, pattern=r"^(local:bg|remote:[A-Za-z0-9][A-Za-z0-9._-]{0,63})$",
           description="local:bg (this phone's background screen) or remote:<nodeId> (an opted-in Mac)")
ID = s(128, 1, pattern=r"^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$")
EPOCH_OR_TEXT = {"type": ["integer", "string"]}
SESSION_SCOPE = s(16, 1, description="all, local or remote (the Broker validates the value)")

ACT_FIELDS = {
    "click": ("x", "y", "space", "button", "count"),
    "type": ("text",),
    "press": ("key", "modifiers"),
    "scroll": ("x", "y", "space", "dx", "dy"),
    "launch": ("app",),
    "screenshot": ("maxWidth",),
}

# name -> (description, input schema, broker action or a callable building several calls)
TOOLS = {
    "haipro_screen_list": ("List the screens HaiPro can see: this phone's background screen and opted-in Macs.",
                           obj(), "screen/list"),
    "haipro_screen_snapshot": ("Read a screen's UI tree (elements with labels and normalized frames).",
                               obj({"target": TARGET, "maxElements": i(1, 400)}, ["target"]), "screen/snapshot"),
    "haipro_screen_act": ("Act on a screen: click, type, press, scroll, launch an app, or take a screenshot. "
                          "Fields allowed depend on `act`.",
                          obj({"target": TARGET,
                               "act": {"type": "string", "enum": sorted(ACT_FIELDS)},
                               "x": {"type": "number"}, "y": {"type": "number"},
                               "space": {"type": "string", "enum": ["normalized", "screen"]},
                               "button": {"type": "string", "enum": ["left", "right"]},
                               "count": i(1, 2), "text": s(2000, 1), "key": s(32, 1),
                               "modifiers": {"type": "array", "maxItems": 4, "items": s(16, 1)},
                               "dx": i(-50, 50), "dy": i(-50, 50), "app": s(200, 1), "maxWidth": i(320, 1600)},
                              ["target", "act"]), "screen_act"),
    "haipro_cards_search": ("Search the owner's people cards by name, organization, role, tags or notes.",
                            obj({"query": s(200, 1), "limit": i(1, 500)}, ["query"]), "assets/cards/search"),
    "haipro_cards_get": ("Read one people card with its interactions.", obj({"id": ID}, ["id"]), "assets/cards/get"),
    "haipro_cards_upsert": ("Create or update a people card (pass id to update; expectedUpdatedAt guards edits).",
                            obj({"id": ID, "name": s(200), "organization": s(200), "role": s(200), "relation": s(64),
                                 "tags": {"type": "array", "maxItems": 32, "items": s(64, 1)},
                                 "channels": {"type": "array", "maxItems": 16, "items": obj(
                                     {"type": s(64, 1), "value": s(500, 1), "label": s(64)}, ["type", "value"])},
                                 "notes": s(4000),
                                 "interaction": obj({"at": EPOCH_OR_TEXT, "summary": s(2000, 1), "channel": s(64)}, ["summary"]),
                                 "expectedUpdatedAt": i(0, 2 ** 53)}), "assets/cards/upsert"),
    "haipro_facts_list": ("List the owner's facts in force, optionally by domain and key.",
                          obj({"domain": s(64), "key": s(128), "includeHistory": b(), "includeRetired": b()}),
                          "assets/facts/list"),
    "haipro_facts_upsert": ("Record or update one fact about the owner (domain + key; the newest value wins).",
                            obj({"domain": s(64, 1), "key": s(128, 1), "value": s(4000, 1), "source": s(200),
                                 "validUntil": EPOCH_OR_TEXT}, ["domain", "key", "value"]), "assets/facts/upsert"),
    "haipro_self_os_get": ("Read the owner's self OS: profile, pillars and nodes, plus the persona (soul) text.",
                           obj({"includeBodies": b(), "includeSoul": b(default=True)}), "self_os"),
    "haipro_daily_front": ("HaiPro Daily's front page: the newest issue whole and the shelf of past ones.",
                           obj({"limit": i(1, 100)}), "daily/front"),
    "haipro_inkboard_list": ("List the owner's step-by-step ink boards.",
                             obj({"query": s(200), "includeArchived": b(), "limit": i(1, 200)}), "inkboard/list"),
    "haipro_pulse_get": ("Read the owner's life pulse (mood, energy, scene, focus, note) and recent history.",
                         obj({"historyLimit": i(0, 50)}), "pulse/get"),
    "haipro_pulse_set": ("Update the owner's life pulse. Only the fields given change.",
                         obj({"mood": s(24), "energy": i(0, 5), "scene": s(40), "focus": s(120), "note": s(500),
                              "source": s(64), "expectedUpdatedAt": i(0, 2 ** 53)}), "pulse/set"),
    "haipro_goals_list": ("List the owner's long-term goals, optionally by state.",
                          obj({"state": {"type": "string", "enum": ["active", "paused", "completed"]}}), "goals/list"),
    "haipro_sessions_list": ("List conversations on this phone and the owner's machines.",
                             obj({"scope": SESSION_SCOPE, "query": s(200), "limit": i(1, 50), "nodeId": s(64),
                                  "provider": s(32), "includeArchived": b()}), "sessions/list"),
    "haipro_sessions_read": ("Read a conversation's messages, newest last.",
                             obj({"scope": SESSION_SCOPE, "sessionId": s(128, 1), "limit": i(1, 200), "beforeSeq": i(0, 2 ** 53),
                                  "maxCharsPerMessage": i(1, 100000), "nodeId": s(64), "provider": s(32)}, ["sessionId"]),
                             "sessions/read"),
    "haipro_sessions_send": ("Queue a message as a conversation's next turn (never interrupts a running one).",
                             obj({"scope": SESSION_SCOPE, "sessionId": s(128, 1), "text": s(20000, 1), "model": s(128),
                                  "nodeId": s(64), "provider": s(32)}, ["sessionId", "text"]), "sessions/send"),
    "haipro_delegate_start": ("Delegate agent work to one of the owner's machines; the result comes back as an event.",
                              obj({"nodeId": s(64, 1), "title": s(120, 1), "prompt": s(20000, 1), "runner": s(32), "provider": s(32),
                                   "model": s(128), "effort": s(32), "backend": s(32), "cwd": s(1024), "workspace": s(1024),
                                   "timeoutSec": i(1, 86400), "notifyThreadId": s(128)}, ["nodeId", "title", "prompt"]),
                              "delegate/start"),
    "haipro_delegate_status": ("Read a delegated task's state (refresh asks the machine again).",
                               obj({"taskId": s(128, 1), "refresh": b()}, ["taskId"]), "delegate/status"),
    "haipro_engine_status": ("Which engine new phone conversations start on (agy or the local T3 Engine) and its health.",
                             obj({"refresh": b()}), "engine/status"),
    "haipro_ota_status": ("HaiPro hot-update state: installed components, last check and last apply.",
                          obj(), "ota/status"),
    "haipro_glasses_status": ("Read live Ray-Ban Meta glasses state via Visor (connected, worn, hinge, battery, Live AI phase, audio routes).",
                              obj(), "glasses/status"),
    "haipro_glasses_speak": ("Speak text aloud into the wearer's Ray-Ban Meta glasses over A2DP, or inject non-disruptively into an active Live AI session.",
                             obj({"text": s(100000, 1), "voice": s(128), "requireWorn": b(), "requireA2dp": b(),
                                  "livePolicy": {"type": "string", "enum": ["inject", "wait", "reject"]},
                                  "collisionPolicy": {"type": "string", "enum": ["wait", "reject"]},
                                  "followUp": b()}, ["text"]), "glasses/speak"),
    "haipro_glasses_capture_frame": ("Capture the latest JPEG frame from an active Ray-Ban Meta Live AI or Live view stream.",
                                     obj(), "glasses/capture_frame"),
    "haipro_glasses_calls_list": ("List recent Ray-Ban Meta Live AI call summaries, timestamps, durations, key-frame IDs, and transcript paths.",
                                  obj({"limit": i(1, 50), "since": i(0, 2 ** 53)}), "glasses/calls/list"),
    "haipro_glasses_calls_read": ("Read a past Ray-Ban Meta Live AI call transcript and metadata by callId, or pass frameId to inspect a saved key frame.",
                                  obj({"callId": s(80, 1), "frameId": s(64, 1), "includeTranscript": b()}, ["callId"]),
                                  "glasses/calls/read"),
    "haipro_device_list": ("List all local and HaiPro Connect devices (glasses, phone background screen, Macs, TV) and online status.",
                           obj(), "device/list"),
    "haipro_device_describe": ("Read self-describing JSON Schema capabilities of any device target (e.g. local:glasses, local:phone_bg, remote:mac-mini).",
                               obj({"target": s(128, 1)}, ["target"]), "device/describe"),
    "haipro_device_invoke": ("Invoke a capability advertised by any local or HaiPro Connect device target.",
                             obj({"target": s(128, 1), "capability": s(128, 1), "payload": {"type": "object"}},
                                 ["target", "capability"]), "device/invoke"),
    "haipro_ambient_config": ("Read or update HaiPro ambient perception rules, quiet hours and switches.",
                              obj(), "ambient/config"),
    "haipro_ambient_recent": ("Read recent ambient perception events and routing decisions.",
                              obj({"limit": i(1, 200), "source": s(64), "since": i(0, 2 ** 53)}), "ambient/recent"),
    "haipro_projects_list": ("List active Project Bots (Supervisors), their triggers, and latest summaries.",
                             obj(), "projects/list"),
    "haipro_invoke": ("Invoke any HaiPro capability through the versioned InvokeBus with RCU rule-bundle routing.",
                      obj({"capability": s(128, 1), "payload": {"type": "object"}}, ["capability"]), "invoke"),
}


class ArgumentError(Exception):
    def __init__(self, field, reason):
        super().__init__("%s: %s" % (field, reason))
        self.field, self.reason = field, reason


class BridgeError(Exception):
    def __init__(self, code, message=""):
        super().__init__(code)
        self.code, self.message = code, message or code


def _type_ok(value, kind):
    if kind == "string":
        return isinstance(value, str)
    if kind == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if kind == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool) and value == value and value not in (float("inf"), float("-inf"))
    if kind == "boolean":
        return isinstance(value, bool)
    if kind == "array":
        return isinstance(value, list)
    if kind == "object":
        return isinstance(value, dict)
    return False


def validate(value, schema, path="arguments"):
    """The subset of JSON Schema the tool schemas use; raises ArgumentError on the first problem."""
    kinds = schema.get("type")
    if kinds is not None:
        kinds = kinds if isinstance(kinds, list) else [kinds]
        if not any(_type_ok(value, k) for k in kinds):
            raise ArgumentError(path, "must be " + " or ".join(kinds))
    if "enum" in schema and value not in schema["enum"]:
        raise ArgumentError(path, "must be one of " + ", ".join(map(str, schema["enum"])))
    if isinstance(value, str):
        if len(value) > schema.get("maxLength", 1 << 30) or len(value) < schema.get("minLength", 0):
            raise ArgumentError(path, "length out of range")
        if "\x00" in value:
            raise ArgumentError(path, "must not contain NUL")
        if "pattern" in schema:
            import re
            if not re.search(schema["pattern"], value):
                raise ArgumentError(path, "invalid format")
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        if value < schema.get("minimum", float("-inf")) or value > schema.get("maximum", float("inf")):
            raise ArgumentError(path, "out of range")
    if isinstance(value, list):
        if len(value) > schema.get("maxItems", 1 << 30):
            raise ArgumentError(path, "too many items")
        for n, item in enumerate(value):
            validate(item, schema.get("items", {}), "%s[%d]" % (path, n))
    if isinstance(value, dict):
        props = schema.get("properties", {})
        for name in schema.get("required", []):
            if name not in value:
                raise ArgumentError(path + "." + name, "is required")
        for name, item in value.items():
            if name not in props:
                if schema.get("additionalProperties", True) is False:
                    raise ArgumentError(path + "." + name, "is not a known field")
                continue
            validate(item, props[name], path + "." + name)


# ---- the bridge -------------------------------------------------------------------------------------

class SocketBridge:
    """The Broker's abstract Unix socket: write the request, half-close, read the answer to EOF."""

    def __init__(self, name=DEFAULT_SOCKET, timeout=BRIDGE_TIMEOUT):
        if not name or "\x00" in name or len(name) > 100:
            raise ValueError("invalid socket name")
        self.name, self.timeout = name, timeout

    def call(self, request):
        data = json.dumps(request, separators=(",", ":")).encode("utf-8")
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
                sock.settimeout(self.timeout)
                sock.connect("\0" + self.name)
                sock.sendall(data)
                sock.shutdown(socket.SHUT_WR)
                chunks, size = [], 0
                while True:
                    chunk = sock.recv(65536)
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > MAX_RESPONSE:
                        raise BridgeError("BROKER_RESPONSE_TOO_LARGE")
                    chunks.append(chunk)
        except socket.timeout:
            raise BridgeError("BROKER_TIMEOUT")
        except OSError as failure:
            raise BridgeError("BROKER_UNAVAILABLE", "Broker socket unavailable: %s" % failure.__class__.__name__)
        return _answer(b"".join(chunks))


class CommandBridge:
    """A configured argv (never a shell): the request JSON on stdin, the answer JSON on stdout."""

    def __init__(self, argv, timeout=BRIDGE_TIMEOUT):
        if not isinstance(argv, list) or not argv or not all(isinstance(a, str) and a and "\x00" not in a for a in argv):
            raise ValueError("bridge command must be a non-empty JSON list of strings")
        self.argv, self.timeout = list(argv), timeout

    def call(self, request):
        data = json.dumps(request, separators=(",", ":")).encode("utf-8")
        try:
            done = subprocess.run(self.argv, input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                  timeout=self.timeout, shell=False, check=False)
        except subprocess.TimeoutExpired:
            raise BridgeError("BROKER_TIMEOUT")
        except OSError as failure:
            raise BridgeError("BROKER_UNAVAILABLE", "Bridge command unavailable: %s" % failure.__class__.__name__)
        if len(done.stdout) > MAX_RESPONSE:
            raise BridgeError("BROKER_RESPONSE_TOO_LARGE")
        if done.returncode != 0 and not done.stdout.strip():
            raise BridgeError("BROKER_UNAVAILABLE", "Bridge command exited %d" % done.returncode)
        return _answer(done.stdout)


def _answer(raw):
    try:
        answer = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        raise BridgeError("BROKER_BAD_RESPONSE")
    if not isinstance(answer, dict) or not isinstance(answer.get("ok"), bool):
        raise BridgeError("BROKER_BAD_RESPONSE")
    if not answer["ok"]:
        message = str(answer.get("message") or answer.get("code") or "BROKER_FAILED")
        code = str(answer.get("code") or message)
        if not code.replace("_", "").isalnum() or not code.isupper():
            code = "BROKER_FAILED"
        raise BridgeError(code, message)
    result = answer.get("result")
    return result if isinstance(result, dict) else {"value": result}


# ---- the server -------------------------------------------------------------------------------------

class Server:
    def __init__(self, bridge):
        self.bridge = bridge
        self.initialized = False

    def haipro(self, action, params):
        request = {"op": "haipro", "action": action}
        request.update(params)
        return self.bridge.call(request)

    def tools_list(self):
        return [{"name": name, "description": desc, "inputSchema": schema} for name, (desc, schema, _) in sorted(TOOLS.items())]

    def call_tool(self, name, arguments):
        """Runs one tool; ArgumentError for bad input, BridgeError for Broker refusals."""
        desc, schema, target = TOOLS[name]
        validate(arguments, schema)
        args = dict(arguments)
        if target == "screen_act":
            act = args.pop("act")
            allowed = set(ACT_FIELDS[act]) | {"target"}
            for field in args:
                if field not in allowed:
                    raise ArgumentError("arguments." + field, "is not used by act=" + act)
            return self.haipro("screen/" + act, args)
        if target == "self_os":
            include_soul = args.pop("includeSoul", True)
            out = {"profile": self.haipro("assets/profile/get", args)}
            if include_soul:
                out["soul"] = self.haipro("assets/soul/get", {})
            return out
        return self.haipro(target, args)

    def handle(self, message):
        """One JSON-RPC message in, the response dict out (None for notifications)."""
        if not isinstance(message, dict) or message.get("jsonrpc") != "2.0" or not isinstance(message.get("method"), str):
            return _error(message.get("id") if isinstance(message, dict) else None, INVALID_REQUEST, "Invalid Request")
        method, params = message["method"], message.get("params", {})
        notification = "id" not in message
        msg_id = message.get("id")
        if not notification and (isinstance(msg_id, bool) or not isinstance(msg_id, (str, int))):
            return _error(None, INVALID_REQUEST, "Invalid Request: id must be a string or integer")
        if params is None:
            params = {}
        if not isinstance(params, dict):
            return None if notification else _error(msg_id, INVALID_PARAMS, "params must be an object")
        if notification:
            if method == "notifications/initialized":
                self.initialized = True
            return None
        try:
            if method == "initialize":
                requested = params.get("protocolVersion")
                version = requested if requested in PROTOCOL_VERSIONS else PROTOCOL_VERSIONS[0]
                return _result(msg_id, {"protocolVersion": version,
                                        "capabilities": {"tools": {"listChanged": False}},
                                        "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
                                        "instructions": INSTRUCTIONS})
            if method == "ping":
                return _result(msg_id, {})
            if method == "tools/list":
                return _result(msg_id, {"tools": self.tools_list()})
            if method == "tools/call":
                name, arguments = params.get("name"), params.get("arguments", {})
                if arguments is None:
                    arguments = {}
                if not isinstance(name, str) or name not in TOOLS:
                    return _error(msg_id, INVALID_PARAMS, "Unknown tool: %s" % (name if isinstance(name, str) else "?"),
                                  {"code": "TOOL_UNKNOWN"})
                if not isinstance(arguments, dict):
                    return _error(msg_id, INVALID_PARAMS, "arguments must be an object", {"code": "ARGUMENT_INVALID"})
                try:
                    result = self.call_tool(name, arguments)
                except ArgumentError as bad:
                    return _error(msg_id, INVALID_PARAMS, "Invalid arguments: %s" % bad,
                                  {"code": "ARGUMENT_INVALID", "field": bad.field, "reason": bad.reason})
                except BridgeError as refused:
                    body = {"error": {"code": refused.code, "message": refused.message}}
                    return _result(msg_id, {"content": [{"type": "text", "text": json.dumps(body, ensure_ascii=False)}],
                                            "structuredContent": body, "isError": True})
                return _result(msg_id, {"content": [{"type": "text", "text": json.dumps(result, ensure_ascii=False)}],
                                        "structuredContent": result, "isError": False})
            return _error(msg_id, METHOD_NOT_FOUND, "Method not found: %s" % method)
        except Exception as failure:  # never let one message take the server down
            return _error(msg_id, INTERNAL_ERROR, "Internal error: %s" % failure.__class__.__name__)

    def serve(self, stdin, stdout):
        while True:
            line = stdin.readline(MAX_LINE + 1)
            if not line:
                return
            if len(line) > MAX_LINE:
                _write(stdout, _error(None, INVALID_REQUEST, "Message too large"))
                # Drain the rest of the oversized line.
                while line and not line.endswith(b"\n" if isinstance(line, bytes) else "\n"):
                    line = stdin.readline(MAX_LINE + 1)
                continue
            text = line.decode("utf-8", "replace") if isinstance(line, bytes) else line
            if not text.strip():
                continue
            try:
                message = json.loads(text)
            except ValueError:
                _write(stdout, _error(None, PARSE_ERROR, "Parse error"))
                continue
            if isinstance(message, list):
                _write(stdout, _error(None, INVALID_REQUEST, "Batches are not supported"))
                continue
            response = self.handle(message)
            if response is not None:
                _write(stdout, response)


def _result(msg_id, result):
    return {"jsonrpc": "2.0", "id": msg_id, "result": result}


def _error(msg_id, code, message, data=None):
    error = {"code": code, "message": message}
    if data is not None:
        error["data"] = data
    return {"jsonrpc": "2.0", "id": msg_id, "error": error}


def _write(stdout, message):
    data = json.dumps(message, ensure_ascii=False, separators=(",", ":")) + "\n"
    if hasattr(stdout, "buffer"):
        stdout.buffer.write(data.encode("utf-8"))
    else:
        stdout.write(data)
    stdout.flush()


def bridge_from(args, env):
    command = args.bridge_command or env.get("HAIPRO_MCP_BRIDGE_COMMAND", "")
    if command:
        try:
            argv = json.loads(command)
        except ValueError:
            raise ValueError("bridge command must be a JSON list of strings")
        return CommandBridge(argv)
    return SocketBridge(args.socket or env.get("HAIPRO_MCP_SOCKET", "") or DEFAULT_SOCKET)


def main(argv=None):
    parser = argparse.ArgumentParser(prog=SERVER_NAME, description="HaiPro Local MCP server (stdio)")
    parser.add_argument("--socket", default="", help="Broker abstract socket name (default %s)" % DEFAULT_SOCKET)
    parser.add_argument("--bridge-command", default="", help="JSON argv list that answers one Broker request on stdin")
    parser.add_argument("--list-tools", action="store_true", help="print the tool names and exit")
    args = parser.parse_args(argv)
    if args.list_tools:
        print("\n".join(sorted(TOOLS)))
        return 0
    try:
        bridge = bridge_from(args, os.environ)
    except ValueError as bad:
        print("haipro-local-mcp: %s" % bad, file=sys.stderr)
        return 2
    Server(bridge).serve(sys.stdin.buffer, sys.stdout)
    return 0


if __name__ == "__main__":
    sys.exit(main())
