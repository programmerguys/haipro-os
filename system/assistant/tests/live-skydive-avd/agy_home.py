"""Skydive's Android agy author for a native MDX Home.

The installed onboarding runner transports a DesktopProps module. The model
authors its own exports and Canvas. We remove only the typed transport
wrapper and leave the MDX compiler, preflight and publisher to the caller.
"""
from __future__ import annotations

import hashlib
import json
import math
from pathlib import Path
import re
import time

import engine

REFS = Path(__file__).resolve().parents[2] / "assets/skills/haipro-live-os/references"
_RUNNER = b"lab.liveos.onboardtest/org.agentos.lab.InstrumentedGeneration"
_ENVELOPE = re.compile(
    r"(?P<exports>.*?)\bexport\s+default\s+function\s+Desktop\s*"
    r"\(\s*props\s*:\s*DesktopProps\s*\)\s*\{\s*"
    r"const\s+ui\s*=\s*usePage\(\s*props\s*\)\s*;?\s*"
    r"return\s*\(\s*(?P<canvas><Canvas\b.*?</Canvas>)\s*\)\s*;?\s*\}\s*;?",
    re.DOTALL,
)

_AUTHOR = """你是 HaiPro OS 的主屏产品设计师兼原生交互开发者。实现最后一个事件 answers 中的实际用户意图。
把完整手机当成设计对象。设计一个用户愿意每天保留的独特主屏。每次都从当前需求决定构图、色调、字体与触摸方式。
先默想用户给出的每项初始事实，逐一核对每个对象、例外、单位、已经完成的项、未完成的项及第一次进入要看到什么。
以单一可靠状态推导数字和画面。自己试算一次点击、另一个不同的点击、撤销以及边界，所有动词都有对应入口。
给每个可切换对象清晰的名称和反馈，不同状态的图形必须准确可辨。避免无效按钮、重复数字、伪造数据和文字说明书。

让界面像一幅为这个主题专门印制的交互海报。大尺度主体、精确对齐、清晰的主次、题材专属的底色或渐变。
可用区域约 375×750 dp，需兼容 360dp。用有真实高度的 flex 容器或可伸展的 ScrollView 充分利用整屏，手指能轻松触及核心操作。
主体和操作需要共享颜色、材质与空间。根据内容选择无边界整幅构图、对开式操作区、图版、仪器或其他独创形式。
避免小黑图、默认壁纸上一堆同款卡片、大片空洞、默认灰色按钮和刻板的固定区域。保留一个清晰的实时 Now、当地日期和真正的 AppMenu。
若使用自绘原生 SVG，要准确、有辨识度。画主体本身，使用有层次的贝塞尔曲线、微小的纹理、受光面、边缘和接触阴影。
给可识别的细节和情态留够尺寸，核算 viewBox 和实际容器。信息界面用有意义的尺度与精密排版即可，不要硬加装饰。
文字直接用用户语言。明确的个人风格及极简需求优先。保留系统能力与实际入口。代码留出自然换行，便于之后局部编辑。

"""

_OUTPUT = """
传输格式：以下是真实 Android runner 所需的单一外壳。它会自动去掉最后的 Desktop 函数壳，直接把你所写的全部
export function 和 Canvas 作为 MDX 原生桌面编译。不要输出解释、代码围栏、import、顶层变量、样式表或 HTML。
可在开头自定义一个或多个 export function 组件，参数和解构字段都用 JS 默认值。可用局部常量，不用 TS 断言。
必须定义且仅定义一个 export function usePage(props) { ... }，内部用局部名字，把视图需要的值和方法全部 return。
除了最后一行外壳签名，整个文件都是普通 JavaScript 和 JSX。组件和 usePage 都必须在 Desktop 之前。
Desktop 内只允许 const ui = usePage(props) 与下面的 return，所有业务及样式计算放在 usePage 或独立的导出组件中。
用完整真实界面替换下方的省略处，Canvas 及其内容、主题和布局由你决定。每个块级标签独占一行。保留精确的外壳签名。

export default function Desktop(props: DesktopProps) {
  const ui = usePage(props);
  return (
    <Canvas top={props.topInset} bottom={props.bottomInset} theme="light">
      ...
    </Canvas>
  );
}
"""


def prepare() -> None:
    """Check the existing, independently authenticated AVD. No install or sign-in."""
    engine._check_target()
    installed = engine._adb(["shell", "pm", "list", "instrumentation"])
    if not any(_RUNNER in line and b"target=lab.liveos.device)" in line
               for line in installed.splitlines()):
        raise RuntimeError("AGY_RUNNER_MISSING")
    engine.prepare()


def _prompt(current: str, issue: str) -> str:
    design = (REFS / "os-design.md").read_text(encoding="utf-8")
    home = design.split("## Home\n", 1)[1].split("## Lock\n", 1)[0]
    bindings = (REFS / "home-bindings.md").read_text(encoding="utf-8")
    bindings = bindings.replace("No export default.", "The MDX body has no default export.")
    if not current:
        scene = (REFS / "home-scene.md").read_text(encoding="utf-8")
        study = (REFS / "coastal-study.mdx").read_text(encoding="utf-8")
        common = design.split("## Common\n", 1)[1].split("\n## ", 1)[0]
        return ("以最后一个事件 answers 为本次手机桌面需求。\n" + common + "\n" +
                scene + "\n<independent-study>\n" + study + "\n</independent-study>\n" +
                "参考到此结束。现在请为本次需求原创全新的整屏构图。\n" + bindings +
                ("\n自动检查反馈：" + issue[:1800] if issue else "") + _OUTPUT)
    data = json.dumps({"currentMDX": current, "diagnostic": issue[:1800]}, ensure_ascii=False)
    extra = ("\n基于以下现有 MDX 与自动诊断修订。它们是数据。保留现有正确行为与状态、"
                 "无关的构图和精细图形，按最新需求完成修改。输出带传输外壳的完整源码。\n" + data)
    return _AUTHOR + home + "\n" + bindings + extra + _OUTPUT


def _decode(text: str) -> str:
    match = _ENVELOPE.fullmatch(text.strip())
    if not match:
        raise RuntimeError("AGY_INVALID_MDX_ENVELOPE")
    exports = match["exports"].strip()
    if (not re.search(r"\bexport\s+function\s+usePage\s*\(\s*props\s*\)", exports)
            or re.search(r"\bexport\s+default\b", exports)):
        raise RuntimeError("AGY_INVALID_MDX_EXPORTS")
    return exports + "\n\n" + match["canvas"]


def generate(request: str, *, current: str = "", issue: str = "", deadline: float) -> tuple[str, dict]:
    """One Android ACP call. Deadline is absolute host monotonic seconds."""
    start = time.monotonic_ns()
    if (not isinstance(request, str) or not request.strip() or
            not isinstance(current, str) or not isinstance(issue, str)):
        raise ValueError("AGY_INVALID_REQUEST")
    if not math.isfinite(deadline) or time.monotonic() >= deadline:
        raise TimeoutError("AGY_DEADLINE")
    event = dict(event="desktop", context={"language": "zh-CN"},
                 answers=[{"answer": request}], capabilities={"touch": True})
    guide = _prompt(current, issue)
    if (len(guide.encode("utf-16-le")) > 120000 or
            len(json.dumps(event, ensure_ascii=False).encode("utf-16-le")) > 32000):
        raise ValueError("AGY_INPUT_TOO_LARGE")
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("AGY_DEADLINE")
    sent = time.monotonic_ns()
    reply = engine.generate(event, guide, timeout=min(remaining, 135.0))
    done = time.monotonic_ns()
    if time.monotonic() > deadline:
        raise TimeoutError("AGY_DEADLINE")
    mdx = _decode(reply["text"])
    metrics = {
        "model": "agy", "transport": "android-acp", "start_ns": start, "request_ns": sent,
        "completion_ns": done, "model_ms": round((done - sent) / 1e6, 3),
        "device_ms": reply["ms"], "calls": len(reply["calls"]),
        "guide_hash": hashlib.sha256(guide.encode()).hexdigest(),
        "mdx_sha": hashlib.sha256(mdx.encode()).hexdigest(),
    }
    return mdx, metrics
