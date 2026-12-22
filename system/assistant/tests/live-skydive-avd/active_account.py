"""Resolve only display identity via the local Codex account API. Never request credentials."""
import json
import subprocess
import threading


def email():
    messages = [
        {"method": "initialize", "id": 1, "params": {"clientInfo": {
            "name": "liveos_qa", "title": "LiveOS QA identity", "version": "1.0"}}},
        {"method": "initialized", "params": {}},
        {"method": "account/read", "id": 2, "params": {"refreshToken": False}},
    ]
    with subprocess.Popen(["codex", "app-server", "--listen", "stdio://"], text=True,
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as cli:
        timeout = threading.Timer(18, cli.kill)
        timeout.start()
        try:
            for message in messages:
                cli.stdin.write(json.dumps(message) + "\n")
                cli.stdin.flush()
                if "id" not in message:
                    continue
                for line in cli.stdout:
                    reply = json.loads(line)
                    if reply.get("id") == message["id"]:
                        break
                else:
                    raise RuntimeError("Codex account query was interrupted")
            account = reply.get("result", {}).get("account") or {}
            if (account.get("type") == "chatgpt" and account.get("workspaceName") in
                    (None, "", "Personal", "个人") and account.get("email")):
                return account["email"]
        finally:
            timeout.cancel()
            cli.terminate()
            try:
                cli.wait(timeout=3)
            except subprocess.TimeoutExpired:
                cli.kill()
    raise RuntimeError("Personal Codex identity unavailable")
