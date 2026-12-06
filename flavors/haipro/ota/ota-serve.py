#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Read-only HTTP distribution of a published HaiPro OS hot update.

    ota-serve.py --dir OUT_DIR [--bind 127.0.0.1] [--port 8788]
                 [--announce-url URL --node-id ID --secret-file KEY [--bridge-url URL]]

Serves exactly two kinds of path from the ``ota-publish.py`` output directory: ``GET /manifest.json``
and ``GET /<file>`` for each file the current manifest names (re-read per request, so publishing a
new version needs no restart). No directory listing, no other files, no writes, no symlinks. Listens
on ``127.0.0.1`` unless ``--bind`` names another address (for example this Mac's Tailscale address);
the phone then needs that host in its OTA ``trustedHosts`` to accept plain http.

``--announce-url`` (the manifest URL as the phone reaches it) queues one ``ota.apply`` event on the
local node bridge once the server is up, the same as running ``ota-push.py`` by hand.
"""
import argparse
import http.server
import json
import os
import pathlib
import sys
import threading
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import otalib  # noqa: E402

CHUNK = 1 << 20


class Catalog:
    """Which files may be served: manifest.json plus what it names, nothing else."""

    def __init__(self, directory):
        self.directory = pathlib.Path(directory).resolve()

    def allowed(self, name):
        if name == "manifest.json":
            return self.file(name)
        try:
            envelope = json.loads((self.directory / "manifest.json").read_text(encoding="utf-8"))
            payload = otalib.validate_payload(envelope["payload"])
        except (OSError, ValueError, KeyError, TypeError, otalib.OtaError):
            return None
        names = {artifact["file"] for artifact in payload["artifacts"].values()}
        return self.file(name) if name in names else None

    def file(self, name):
        if not otalib.FILE_NAME.match(name):
            return None
        path = self.directory / name
        if path.is_symlink() or not path.is_file() or path.resolve().parent != self.directory:
            return None
        return path


def make_handler(catalog):
    class Handler(http.server.BaseHTTPRequestHandler):
        server_version = "haipro-ota"
        sys_version = ""

        def log_message(self, fmt, *args):
            sys.stderr.write("ota-serve {} {}\n".format(self.command, self.path.split("?")[0][:200]))

        def refuse(self, status):
            body = json.dumps({"error": status}).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def serve(self, head):
            raw = self.path
            if "?" in raw or "#" in raw or not raw.startswith("/") or raw.count("/") != 1:
                return self.refuse(404)
            path = catalog.allowed(raw[1:])
            if path is None:
                return self.refuse(404)
            size = path.stat().st_size
            self.send_response(200)
            self.send_header("Content-Type", "application/json" if path.suffix == ".json" else "application/octet-stream")
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if head:
                return None
            with open(path, "rb") as handle:
                for block in iter(lambda: handle.read(CHUNK), b""):
                    self.wfile.write(block)
            return None

        def do_GET(self):
            self.serve(False)

        def do_HEAD(self):
            self.serve(True)

        def do_POST(self):
            self.refuse(405)

        do_PUT = do_DELETE = do_PATCH = do_POST

    return Handler


def build_server(directory, bind="127.0.0.1", port=8788):
    catalog = Catalog(directory)
    if not (catalog.directory / "manifest.json").is_file():
        raise otalib.OtaError("MANIFEST_MISSING")
    return http.server.ThreadingHTTPServer((bind, port), make_handler(catalog))


def announce(url, node_id, secret_file, bridge_url):
    push = load_push()
    bridge = otalib.load_bridge()
    request_id = "ota-" + uuid.uuid4().hex[:16]
    data = push.event_data(request_id, manifest_url=url)
    print(push.push(bridge, node_id, bridge.load_secret(secret_file), data, bridge_url))
    print("request " + request_id)


def load_push():
    import importlib.util
    spec = importlib.util.spec_from_file_location("haipro_ota_push", pathlib.Path(__file__).resolve().parent / "ota-push.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def main(argv=None):
    parser = argparse.ArgumentParser(description="Serve a published HaiPro OS hot update (read-only)")
    parser.add_argument("--dir", required=True, help="ota-publish.py --out-dir")
    parser.add_argument("--bind", default="127.0.0.1", help="listen address (default 127.0.0.1; name a Tailscale address explicitly)")
    parser.add_argument("--port", type=int, default=8788)
    parser.add_argument("--announce-url", help="after start, push ota.apply with this manifest URL through the node bridge")
    parser.add_argument("--node-id", default=os.environ.get("HAIPRO_NODE_ID", ""))
    parser.add_argument("--secret-file", default=os.environ.get("HAIPRO_NODE_SECRET_FILE"))
    parser.add_argument("--bridge-url", default="http://127.0.0.1:8787")
    args = parser.parse_args(argv)
    try:
        server = build_server(args.dir, args.bind, args.port)
    except otalib.OtaError as error:
        sys.stderr.write("error: {}\n".format(error.code))
        return 2
    if args.bind not in ("127.0.0.1", "::1", "localhost"):
        sys.stderr.write("warning: listening on {} (not loopback); keep it on a private network such as Tailscale\n".format(args.bind))
    sys.stderr.write("HaiPro OTA serving {} on {}:{}\n".format(server.RequestHandlerClass and args.dir, args.bind, server.server_address[1]))
    if args.announce_url:
        thread = threading.Thread(target=lambda: _announce_safely(args), daemon=True)
        thread.start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


def _announce_safely(args):
    try:
        announce(args.announce_url, args.node_id, args.secret_file, args.bridge_url)
    except Exception as error:  # Announcing is best effort; serving goes on.
        sys.stderr.write("announce failed: {}\n".format(getattr(error, "code", type(error).__name__)))


if __name__ == "__main__":
    sys.exit(main())
