#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Assemble the single-file board from the sources in this folder.

Fonts and icons are read from a local Taku Mobile Design System package
(read only; its `skill/taku-design-system/assets` directory, passed as
FUSION_DS_ASSETS) and inlined, so the result has no local file dependencies.
The built file inlines the design-system fonts, so it is written under the
ignored `out/fusion-board/` and never committed.
"""
import base64
import os
import json
import pathlib
import re
import sys

SRC = pathlib.Path(__file__).resolve().parent
OUT = SRC.parents[3] / "out" / "fusion-board" / "board.html"
DS = pathlib.Path(os.environ.get("FUSION_DS_ASSETS", ""))

UI = """bookmark chat apps settings mic search history close check arrow-up arrow-up-right arrow-right expand share
copy at plus more window chevron-right chevron-left chevron-down pencil internet scissors comment list-bullet
calendar refresh stop bell data app tools edit type""".split()
FALLBACK = "send wifi signal camera document link image mail light-mode dark-mode keyboard phone".split()
ZH_RANGE = "U+0000-2013,U+2015-2017,U+201A-201B,U+201E-2025,U+2027-2E7F"


def b64(path):
    return base64.b64encode(path.read_bytes()).decode()


def icon(path):
    text = path.read_text()
    m = re.search(r"<svg([^>]*)>(.*)</svg>", text, re.S)
    if not m:
        sys.exit(f"cannot parse {path}")
    attrs, inner = m.group(1), m.group(2).strip()
    vb = re.search(r'viewBox="([^"]+)"', attrs).group(1)
    fill = re.search(r'\bfill="([^"]+)"', attrs)
    stray = set(re.findall(r"#[0-9a-fA-F]{6}", inner))
    if stray:
        print(f"note: {path.name} carries literal colours {sorted(stray)}")
    return {"vb": vb, "f": fill.group(1) if fill else "none", "d": re.sub(r"\s+", " ", inner)}


def main():
    if not (DS / "fonts").is_dir():
        sys.exit("set FUSION_DS_ASSETS to the design system package's skill/taku-design-system/assets directory")
    OUT.parent.mkdir(parents=True, exist_ok=True)
    fonts = "\n".join([
        f'@font-face{{font-family:"Space Zh";src:url(data:font/woff2;base64,{b64(DS / "fonts/space-grotesk.woff2")}) format("woff2");font-weight:300 700;unicode-range:{ZH_RANGE}}}',
        f'@font-face{{font-family:"Hanken Zh";src:url(data:font/woff2;base64,{b64(DS / "fonts/hanken-grotesk.woff2")}) format("woff2");font-weight:100 900;unicode-range:{ZH_RANGE}}}',
        f'@font-face{{font-family:"Doto";src:url(data:font/woff2;base64,{b64(DS / "fonts/doto.woff2")}) format("woff2");font-weight:100 900}}',
    ])
    icons = {}
    for name in UI:
        icons[name] = icon(DS / "icons/ui" / f"{name}.svg")
    for name in FALLBACK:
        icons[name] = icon(DS / "icons/fallback" / f"{name}.svg")

    def glyph(name, size):
        i = icons[name]
        return f'<svg class="ic" width="{size}" height="{size}" viewBox="{i["vb"]}" fill="{i["f"]}" aria-hidden="true">{i["d"]}</svg>'

    mark_src = (DS / "brand/kit/taku-mark-on-light.svg").read_text()
    flag = re.search(r'<path d="([^"]+)"', mark_src).group(1)
    mark = (f'<svg viewBox="0 0 214 214" fill="none" aria-hidden="true"><path d="{flag}" style="fill:var(--logo)"/>'
            '<circle cx="156.8" cy="127.6" r="42.9" fill="#ff5a1f"/></svg>')

    js = (SRC / "board.src.js").read_text().replace("/*__ICONS__*/{}", json.dumps(icons, ensure_ascii=False, separators=(",", ":")))
    if "</script" in js.lower():
        sys.exit("script source contains a closing script tag")
    html = (SRC / "board.src.html").read_text()
    html = html.replace("/*__FONTS__*/", fonts)
    html = html.replace("/*__CSS__*/", (SRC / "board.src.css").read_text())
    html = html.replace("__MARK__", mark)
    html = html.replace("__SUN__", glyph("light-mode", 16)).replace("__MOON__", glyph("dark-mode", 16))
    html = html.replace("/*__JS__*/", js)
    left = re.findall(r"__[A-Z]+__", html)
    if left:
        sys.exit(f"unfilled placeholders: {sorted(set(left))}")
    OUT.write_text(html)
    print(f"wrote {OUT} ({OUT.stat().st_size / 1024:.0f} KB, {len(icons)} icons)")


if __name__ == "__main__":
    main()
