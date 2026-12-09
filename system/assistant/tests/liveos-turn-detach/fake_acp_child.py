#!/usr/bin/env python3
"""A fake `agy acp` child for the detached-turn host tests.

Newline-delimited JSON-RPC 2.0 on stdin/stdout, one thread per prompt, every frame written and
flushed as one line (stdout is a file here: the journal). The prompt text is the script:

  stream N MS [permission K] [tool K] [thought K] [exit K]

N chunks "w001 " … (every 7th carries a multi-byte character) at one chunk per MS milliseconds;
at chunk K: ask a permission and wait for the answer / report a tool call / think for a moment /
exit at once without answering (a crash). session/cancel ends the prompt as "cancelled".
Every permission answer received is appended to $FAKE_LOG as one JSON line.
"""
import json
import os
import sys
import threading
import time

lock = threading.Lock()
answers = {}
answered = {}
cancelled = set()
sessions = [0]


def send(message):
    message["jsonrpc"] = "2.0"
    data = (json.dumps(message, ensure_ascii=False) + "\n").encode("utf-8")
    with lock:
        sys.stdout.buffer.write(data)
        sys.stdout.buffer.flush()


def update(session, body):
    send({"method": "session/update", "params": {"sessionId": session, "update": body}})


def chunk(k):
    return "w%03d%s " % (k, "é中" if k % 7 == 0 else "")


def log(entry):
    path = os.environ.get("FAKE_LOG")
    if not path:
        return
    with open(path, "a", encoding="utf-8") as out:
        out.write(json.dumps(entry) + "\n")


def run_prompt(request_id, session, script):
    words = script.split()
    n, ms = int(words[1]), int(words[2])
    marks = {}
    for i in range(3, len(words) - 1, 2):
        marks[words[i]] = int(words[i + 1])
    for k in range(1, n + 1):
        if session in cancelled:
            send({"id": request_id, "result": {"stopReason": "cancelled"}})
            return
        if marks.get("exit") == k:
            os._exit(3)
        if marks.get("thought") == k:
            update(session, {"sessionUpdate": "agent_thought_chunk", "content": {"type": "text", "text": "thinking %d" % k}})
        if marks.get("tool") == k:
            update(session, {"sessionUpdate": "tool_call", "toolCallId": "call-%d" % k, "title": "Read file", "kind": "read", "status": "pending"})
            update(session, {"sessionUpdate": "tool_call_update", "toolCallId": "call-%d" % k, "status": "completed"})
        if marks.get("permission") == k:
            ask = 9000 + k
            event = threading.Event()
            with lock:
                answers[ask] = event
            send({"id": ask, "method": "session/request_permission", "params": {
                "sessionId": session, "toolCall": {"toolCallId": "perm-%d" % k, "title": "Write file"},
                "options": [{"optionId": "yes", "kind": "allow_once", "name": "Allow"},
                            {"optionId": "no", "kind": "reject_once", "name": "Reject"}]}})
            event.wait()
            log({"session": session, "ask": ask, "outcome": answered.get(ask)})
        update(session, {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": chunk(k)}})
        time.sleep(ms / 1000.0)
    send({"id": request_id, "result": {"stopReason": "end_turn"}})


def main():
    stdin = sys.stdin.buffer
    while True:
        raw = stdin.readline()
        if not raw:
            # Never happens while the child holds its FIFO read-write; kept for the pipe fallback.
            return
        try:
            message = json.loads(raw.decode("utf-8"))
        except ValueError:
            continue
        method = message.get("method", "")
        mid = message.get("id")
        params = message.get("params") or {}
        if mid is not None and not method:
            event = answers.pop(mid, None)
            if event is not None:
                answered[mid] = (message.get("result") or {}).get("outcome")
                event.set()
            continue
        if method == "initialize":
            send({"id": mid, "result": {"protocolVersion": 1, "agentInfo": {"name": "fake", "version": "1"},
                                         "agentCapabilities": {"loadSession": True}}})
        elif method == "session/new":
            sessions[0] += 1
            send({"id": mid, "result": {"sessionId": "s-%d-%d" % (os.getpid(), sessions[0])}})
        elif method == "session/load":
            send({"id": mid, "result": {}})
        elif method == "session/prompt":
            text = "".join(b.get("text", "") for b in params.get("prompt", []) if b.get("type") == "text")
            threading.Thread(target=run_prompt, args=(mid, params.get("sessionId"), text), daemon=True).start()
        elif method == "session/cancel":
            cancelled.add(params.get("sessionId"))
        elif mid is not None:
            send({"id": mid, "error": {"code": -32601, "message": "Method not found"}})


if __name__ == "__main__":
    main()
