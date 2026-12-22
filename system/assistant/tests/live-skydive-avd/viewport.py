"""Collect visible text geometry from only the synthetic foreground Home fixture."""
import re
import subprocess
from xml.etree import ElementTree


def snapshot(ui, base):
    ui._target()
    raw = subprocess.check_output(ui.ADB + ["exec-out", "uiautomator", "dump", "/dev/tty"], timeout=18)
    ui._target()
    if b"</hierarchy>" not in raw or ui.source() != base:
        raise RuntimeError("Visible tree not available")
    tree = ElementTree.fromstring(raw.split(b"</hierarchy>")[0] + b"</hierarchy>")
    text = []
    for node in tree.iter("node"):
        a = node.attrib
        if not a.get("text") or a.get("package") != "org.agentos.agent" or a.get("password") != "false":
            continue
        x, y, r, b = map(int, re.findall(r"-?\d+", a["bounds"]))
        if b > y and r > x:
            text.append(dict(text=a["text"][:42], top=y, height=b-y))
    if not text:
        raise RuntimeError("No visible text")
    return dict(visibleText=text[:32], largestVisibleText=max(text, key=lambda x: x["height"]))
