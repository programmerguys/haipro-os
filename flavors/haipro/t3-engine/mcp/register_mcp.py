#!/usr/bin/env python3
"""Register the HaiPro Local MCP server with the providers of the phone's T3 Engine.

Runs inside the T3 server's namespace (``t3-engine-ctl.sh mcp-register``) or against any T3 home
given with ``--home``. Idempotent; every file it writes is owner-only (0600).

Targets (``--targets``, default all):

* ``standard``: ``<home>/.haipro/mcp.json``, the plain ``{"mcpServers": {...}}`` document for
  any MCP client, and the reference copy of what was registered.
* ``codex``: a managed block in ``<home>/.codex/config.toml`` (``[mcp_servers.<name>]``).
* ``claude``: ``mcpServers.<name>`` in ``<home>/.claude.json`` (user scope).
* ``gemini``: ``mcpServers.<name>`` in ``<home>/.gemini/settings.json``.

``--remove`` takes the entry out of every target again. Nothing else in those files is changed.
"""

import argparse
import json
import os
import re
import sys
import tempfile

NAME = re.compile(r"^[a-z][a-z0-9-]{0,40}$")
SOCKET = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$")
TARGETS = ("standard", "codex", "claude", "gemini")
BEGIN = "# >>> %s (managed by haipro register_mcp.py) >>>"
END = "# <<< %s <<<"


def safe_path(value, what):
    if not value or not os.path.isabs(value) or any(c in value for c in "\n\r\x00\"'\\"):
        raise ValueError("%s must be an absolute path without quotes or control characters" % what)
    return value


def entry(args):
    out = {"command": args.python, "args": [args.server]}
    if args.socket:
        out["args"] += ["--socket", args.socket]
    return out


def write_private(path, text):
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=os.path.dirname(path))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as out:
            out.write(text)
            out.flush()
            os.fsync(out.fileno())
        os.chmod(tmp, 0o600)
        os.replace(tmp, path)
    except BaseException:
        if os.path.exists(tmp):
            os.unlink(tmp)
        raise


def read_json(path):
    if not os.path.exists(path):
        return {}
    with open(path, encoding="utf-8") as source:
        data = json.load(source)
    if not isinstance(data, dict):
        raise ValueError("%s is not a JSON object; left unchanged" % path)
    return data


def merge_json(path, name, value):
    """Sets (or with value None removes) mcpServers.<name>, keeping every other key."""
    data = read_json(path)
    servers = data.get("mcpServers")
    if servers is None:
        servers = {}
    if not isinstance(servers, dict):
        raise ValueError("%s has a non-object mcpServers; left unchanged" % path)
    if value is None:
        if name not in servers:
            return False
        del servers[name]
    else:
        if servers.get(name) == value:
            return False
        servers[name] = value
    data["mcpServers"] = servers
    write_private(path, json.dumps(data, indent=2, ensure_ascii=False) + "\n")
    return True


def toml_string(value):
    # JSON string escapes are valid TOML basic-string escapes for these values (validated paths/names).
    return json.dumps(value, ensure_ascii=False)


def codex_block(name, value):
    lines = [BEGIN % name, "[mcp_servers.%s]" % name, "command = %s" % toml_string(value["command"]),
             "args = [%s]" % ", ".join(toml_string(a) for a in value["args"]), END % name]
    return "\n".join(lines) + "\n"


def merge_codex(path, name, value):
    text = ""
    if os.path.exists(path):
        with open(path, encoding="utf-8") as source:
            text = source.read()
    begin, end = BEGIN % name, END % name
    pattern = re.compile(re.escape(begin) + r".*?" + re.escape(end) + r"\n?", re.S)
    stripped = pattern.sub("", text)
    if value is None:
        if stripped == text:
            return False
        write_private(path, stripped)
        return True
    if re.search(r"(?m)^\[mcp_servers\.%s\]" % re.escape(name), stripped):
        raise ValueError("%s already defines [mcp_servers.%s] outside the managed block; left unchanged" % (path, name))
    block = codex_block(name, value)
    updated = (stripped.rstrip("\n") + "\n\n" if stripped.strip() else "") + block
    if updated == text:
        return False
    write_private(path, updated)
    return True


def main(argv=None):
    parser = argparse.ArgumentParser(description="Register haipro-local-mcp with the T3 Engine's providers")
    parser.add_argument("--home", required=True, help="the T3 home (inside the chroot: /t3-home)")
    parser.add_argument("--server", required=True, help="absolute path of haipro_local_mcp.py as the providers see it")
    parser.add_argument("--python", default="/usr/bin/python3")
    parser.add_argument("--name", default="haipro-local")
    parser.add_argument("--socket", default="", help="Broker socket name, when not the default")
    parser.add_argument("--targets", default=",".join(TARGETS))
    parser.add_argument("--remove", action="store_true")
    args = parser.parse_args(argv)
    try:
        home = safe_path(args.home, "--home")
        safe_path(args.server, "--server")
        safe_path(args.python, "--python")
        if not NAME.match(args.name):
            raise ValueError("--name must match %s" % NAME.pattern)
        if args.socket and not SOCKET.match(args.socket):
            raise ValueError("--socket must match %s" % SOCKET.pattern)
        targets = [t for t in args.targets.split(",") if t]
        unknown = [t for t in targets if t not in TARGETS]
        if unknown or not targets:
            raise ValueError("--targets must be a comma list of " + ", ".join(TARGETS))
        value = None if args.remove else entry(args)
        changed = {}
        for target in targets:
            if target == "standard":
                changed[target] = merge_json(os.path.join(home, ".haipro", "mcp.json"), args.name, value)
            elif target == "codex":
                changed[target] = merge_codex(os.path.join(home, ".codex", "config.toml"), args.name, value)
            elif target == "claude":
                changed[target] = merge_json(os.path.join(home, ".claude.json"), args.name, value)
            else:
                changed[target] = merge_json(os.path.join(home, ".gemini", "settings.json"), args.name, value)
    except (ValueError, OSError) as failure:
        print("register_mcp: %s" % failure, file=sys.stderr)
        return 2
    print(json.dumps({"name": args.name, "removed": args.remove, "changed": changed}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
