"""Private, ephemeral evidence for the author. Never evaluate or log the document."""
from pathlib import Path
import json
import re
import subprocess
from time import monotonic

GEOMETRY = Path(__file__).with_name('geometry.mjs')


def syntax(issue, compiled):
    """Return identifiers, never compiled lines or install paths, from TypeScript positions."""
    hints = []
    lines = (compiled or '').splitlines()
    for code, line, column in re.findall(r'TS(\d+) L(\d{1,6}):(\d{1,6})', issue):
        if not 1 <= int(line) <= len(lines) or int(column)<1:
            continue
        # TypeScript columns count UTF-16 units.
        start = (int(column)-1)*2
        tail = lines[int(line)-1].encode('utf-16-le')[start:].decode('utf-16-le','ignore')
        token = re.match(r'[a-zA-Z_$][\w$]{0,48}(?:\.[a-zA-Z_$][\w$]{0,48})?', tail)
        if token:
            hints.append(f'TS{code} 报错位置在 {token[0]}。')
    if 'TS7031' in issue:
        hints.append('组件形参里每个解构字段必须有 JS 默认值。例如 export function Artwork({size=230,active=false,index=0}={}) {...}。回调函数不要解构未知类型。')
    if 'TS2345' in issue:
        hints.append('函数需要匹配自己的实参类型，不传未知字段，不要把带参数的 handler 直接交给 onPress。用明确的闭包。')
    if 'TS7006' in issue:
        hints.append('给这些函数参数逐个写默认值。不能添加冒号类型，MDX 只能解析 JavaScript。')
    if 'TS7053' in issue:
        hints.append('不要保留字符串下标访问固定键对象。让选择状态保存数字位置，在数组上通过 map 和下标更新。')
    if 'TS2367' in issue or 'TS2339' in issue:
        hints.append('检查空数组推断为 never[] 以及常量类型被过度收窄。历史序列可用字符串或带初始元素的数组表示。')
    if 'MDX_PARSE' in issue:
        hints.append('检查指定行，删除类型注解和 as 断言。函数和文档之间有空行。')
    if '点击' in issue:
        hints.append('每个 onPress / onSelect 都要产生有效变化。无关的操作和无用回调应整个去除。')
    return list(dict.fromkeys(hints))[:7]


def geometry(compiled, deadline):
    if not compiled or '<Svg' not in compiled or deadline-monotonic()<1:
        return []
    try:
        result = subprocess.run(['node',str(GEOMETRY)],input=compiled,text=True,capture_output=True,
                                check=True,timeout=min(1.5,deadline-monotonic()))
        notes = json.loads(result.stdout)
        return [s[:200] for s in notes[:3] if isinstance(s,str)] if isinstance(notes,list) else []
    except (OSError, subprocess.SubprocessError, ValueError):
        # Advisory only. The normal native compiler and type check remain mandatory.
        return []


def risks(mdx, compiled, deadline):
    findings = geometry(compiled, deadline)
    if not re.search(r'<(?:AppMenu|props\.Shortcut)\b|props\.openAllApps\b',mdx):
        findings.append('缺少真正的应用入口。若用户没有特别要求，请用 AppMenu 打开全部应用。')
    if '<Now' not in mdx and 'new Date(' not in mdx:
        findings.append('没有发现桌面时钟。除非用户要求隐藏，保留系统时间。')
    if re.search(r'(?:const|let)\s+\w+\s*=\s*Math\.(?:round|floor|ceil)\(',mdx):
        findings.append('有取整的中间值。检查分数和总量。非整数数量请保留所需小数，只格式化最终显示。')
    if not re.search(r'\b(?:flex|flexGrow)\s*:\s*[1-9]|\b(?:spread|grow)\b',mdx):
        findings.append('检查页面能否铺满。主内容父级需要真实可伸展的高度，给出足够大的主视觉和容易点击的操作。')
    if '<Artwork' not in mdx:
        findings.append('主视觉组件未显示。请按实际参数使用 Artwork。')
    if len(re.findall(r'<Now\b(?![^>]*\bdate\b)',mdx)) > 1:
        findings.append('存在重复时钟，保留一个。')
    if re.search(r'<Svg\b[^>]*\bwidth=["\']100%',mdx):
        findings.append('SVG 使用百分比宽度。确认父级有确定宽度，尤其是行内居中元素和多个图形。')
    if '<Choice' in mdx and '.map(' in mdx and '<Row' in mdx:
        findings.append('核对批量选项换行后的总高度，禁止固定高度截断或重叠。')
    return findings


def equivalent(original, prepared, deadline):
    """Accept checker-inferred annotations only if emitted JavaScript is byte-identical."""
    if deadline-monotonic()<.1:
        return False
    try:
        check=subprocess.run(['node', str(GEOMETRY.with_name('same_runtime.mjs'))],
                             input=json.dumps(dict(original=original,prepared=prepared)),
                             text=True,timeout=min(2,deadline-monotonic()),check=True,capture_output=True)
        return check.stdout.strip()=='same'
    except (OSError,subprocess.SubprocessError):
        return False
