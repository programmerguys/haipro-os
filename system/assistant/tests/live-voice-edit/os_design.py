"""Route the installed HaiPro OS design guidance by host surface, not by task vocabulary."""
from pathlib import Path
import re

REFERENCES = Path(__file__).resolve().parents[2] / "assets/skills/haipro-live-os/references"
SURFACES = {
    "home":"Home", "onboarding":"Onboarding", "lock":"Lock", "controls":"Controls",
    "notification":"Notification", "assistant":"Assistant", "application":"Application",
    "minusone":"MinusOne", "edit":"LocalEdit", "feed":"Feed", "panel":"Panel",
}


def read(name):
    text=(REFERENCES/name).read_text(encoding="utf-8").strip()
    if not text:
        raise ValueError("EMPTY_LIVEOS_DESIGN")
    return text


def design_for(surface, *, library=False):
    if surface not in SURFACES:
        raise ValueError("UNKNOWN_SURFACE")
    parts=re.split(r"^## ([A-Za-z]+)\s*$", read("os-design.md"), flags=re.M)
    keys=parts[1::2]
    sections=dict(zip(keys,parts[2::2]))
    target=SURFACES[surface]
    def section(name):
        if keys.count(name)!=1 or not sections[name].strip():
            raise ValueError("INVALID_DESIGN_SECTION")
        return "## "+name+"\n"+sections[name].strip()
    content=["# HaiPro OS",section("Common")]
    if surface in ("feed","panel"):
        content.append(read("feed-panel.md"))
    else:
        content.append(section(target))
    if library:
        content.append(read("livekit.md"))
    return "\n\n".join(content)

