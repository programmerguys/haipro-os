"""Incrementally extend a running RN module. The first program owns its state and layout.

An insertion point is chosen by the model. Only that point can change during
the continuation. It may call OS APIs in scope and has the same type contract.
"""
from pathlib import Path
from time import monotonic, monotonic_ns as ns
import json
import re
import threading
import subprocess
import select

import measure
import milestones
from os_design import design_for

HERE = Path(__file__).resolve().parent
SLOT = re.compile(r'\{\s*/\*\s*@more\s*\*/\s*\}')
INITIAL = ('flight','date','from','to','depart')


def extend(base, delta, *, mdx=False):
    """Append only a complete expression at the model-selected JSX boundary."""
    slots = list(SLOT.finditer(base))
    if len(slots) != 1:
        raise milestones.InvalidStream('expected_one_boundary')
    raw = delta.strip()
    if raw.startswith('\x60\x60\x60') and raw.endswith('\x60\x60\x60') and '\n' in raw:
        raw = raw.split('\n', 1)[1][:-3].strip()
    if not raw.startswith('<') or not raw.endswith('>') or SLOT.search(raw):
        raise milestones.InvalidStream('expected_jsx')
    loc = slots[0]
    combined=base[:loc.start()]+raw+base[loc.end():]
    return combined if mdx else milestones.source(combined)


def document(raw):
    source=raw.strip()
    if source.startswith(("\x60\x60\x60mdx\n","\x60\x60\x60jsx\n","\x60\x60\x60\n")) and source.endswith("\x60\x60\x60"):
        source=source.split("\n",1)[1][:-3].strip()
    if len(source.encode())>milestones.MAX_BYTES or not source:
        raise milestones.InvalidStream("MDX_SIZE")
    return source+"\n"


class Compiler:
    """Keep MDX parsing warm without evaluating document JavaScript."""
    def __enter__(self):
        cli=HERE.parents[2]/"agent-app/scripts/live-mdx.mjs"
        self.proc=subprocess.Popen(["node",cli,"--worker"],stdin=subprocess.PIPE,stdout=subprocess.PIPE,
                                   stderr=subprocess.DEVNULL)
        return self

    def __call__(self,source):
        self.proc.stdin.write(json.dumps({"target":"home","source":source},ensure_ascii=False).encode()+b"\n")
        self.proc.stdin.flush()
        if not select.select([self.proc.stdout],[],[],6)[0]:
            raise TimeoutError("MDX_COMPILER")
        result=json.loads(self.proc.stdout.readline())
        if not result["ok"]:
            raise milestones.InvalidStream(result["issue"])
        return milestones.source(result["code"])

    def __exit__(self,*_args):
        self.proc.stdin.close()
        try:
            self.proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        self.proc.stdout.close()


def issue_for(text, facts, final):
    words = ''.join(text.split())
    labels = list(facts) if final else INITIAL
    missing = [facts[k] for k in labels if ''.join(facts[k].split()) not in words]
    if missing:
        return 'Render these exact values as visible text inside the travel material: '+json.dumps(missing,ensure_ascii=False)+' . Preserve <Now date /> separately for today.'
    if not final:
        if len(SLOT.findall(text)) != 1:
            return 'Choose one insertion point within the JSX and place {/* @more */} there exactly once.'
        if any(facts[k] in text for k in ('originCode','destinationCode','arrive')):
            return 'Show the departure now. Airport codes and arrival belong to the continuation.'
        missing=[v for v in ('saveData','props.data','身份证','手机','充电线','出发清单','演示行程') if v not in text]
        if missing:
            return 'Missing exact text or API: '+','.join(missing)+' . Add these exact values as shown. Include the literal Chinese heading 出发清单 on screen.'
    return ''


class StreamClock:
    """Record actual nonempty content delivery, without blocking the SSE reader."""
    def __init__(self, record):
        self.record = record
        self.first = threading.Event()

    def __call__(self, content):
        if not content:
            return
        t = ns()
        self.record.setdefault('first_token_ns',t)
        self.record['last_token_ns'] = t
        self.record['deltas'] = self.record.get('deltas',0)+1
        self.record['chars'] = self.record.get('chars',0)+len(content)
        self.first.set()


def first_request(request, facts):
    # Skydive sometimes copies the whole screen into an imperative. Defer the
    # repeated detail values along with the structured fields they refer to.
    pending=sorted({v for k,v in facts.items() if k not in INITIAL and v}, key=len, reverse=True)
    for v in pending:
        request=request.replace(v, "…")
    return re.sub(r'…(?:[，,、\s-]*…)+', '…',request)


def generate(key, channel, request, facts, favorites, timing, clock, *, base='', prior='', problem=''):
    mdx = timing.get('format')=='mdx'
    guide = design_for('home')+'\n'+(HERE/('progressive-mdx.md' if mdx else 'progressive.md')).read_text()
    timing['design_sha256'] = measure._sha(guide)
    if not base:
        task = 'First program. Return one complete Desktop TSX module. Only render these travel facts now:\n'
        if mdx:
            task=task.replace("Desktop TSX module","complete Home MDX document")
        if mdx:
            task += '可见机票数据，在夜色材质内逐字写入以下文本。航班号 '+facts['flight']+'，出发日期 '+facts['date']+'，从 '+facts['from']+' 飞往 '+facts['to']+'，起飞 '+facts['depart']+'，角标 演示行程。不要使用 props.flight 等不存在的字段。'
        else:
            task += json.dumps(dict({k:facts[k] for k in INITIAL},badge="演示行程"),ensure_ascii=False)
        task += '\nFavorite apps (package:display name): '+json.dumps(favorites, ensure_ascii=False)
        task += '\nSkydive task (deferred travel details elided): '+first_request(request,facts)
        task += '\n当前只写首屏。只展示提供的五项行程信息，加上演示行程字样。特别放大起飞时刻，独立大字 54dp。应用图标和出发清单要能点。机场、到达时刻和飞行时长交给下一段补上，不要猜测或画占位符。只留一个 {/* @more */} 注释在适合显示详细航线的位置。代码精练，不写其它注释。'

        if mdx:
            task += '\n主屏上的当地时钟用 <Now size={48}/> ，今天的日期只用 <Now date/>。机票上的日期是未来的出行日，必须额外写在深色登机牌内。不要把出行日放在系统时钟旁。保持清晰的纵向节奏，Tabular 数字，把起飞二字放在起飞时间附近，尽量让航班号和登机牌日期在同一行。用夜蓝底 Tile 和 Trail 航线图表达城市关系，醒目展示起飞时间。用明亮的 Tile 放“出发清单”，带 Gauge 和并排的三个 Choice。保留四个真实应用和 AppMenu，摆在下半屏磨砂玻璃质感的区域内。注意控制间距和视觉层次。整屏输出为 MDX，直接从 <Canvas 开始。'
    else:
        task = ('Continuation. Output JUST the new JSX subtree for the @more position. No module. '
                'All these additional facts must be visible immediately in the new subtree:\n'
                +json.dumps({k:v for k,v in facts.items() if k not in INITIAL},ensure_ascii=False)
                +'\nThe already committed program is:\n'+base)
    messages = [dict(role='system',content=guide),dict(role='user',content=task)]
    if problem:
        messages.extend([dict(role='assistant',content=prior),dict(role='user',content=problem+
                          (' Return ONLY the corrected JSX subtree.' if base else ' Return the corrected MDX document.' if mdx else ' Return the corrected TSX file.'))])
    return milestones._complete(key,messages,clock,timing,monotonic()+24,channel=channel,
                                effort='medium' if base else 'low')


def timing_evidence(report, offset, error_ns):
    """Use device-side event brackets, not the scheduling time of the test helper."""
    more=next(t for t in report['turns'] if t['phase']=='more')
    for tap in report['interactions']:
        begin=tap['down_ms']*1_000_000-offset
        end=(tap['up_ms']+1)*1_000_000-offset
        tap['during_request']=(more.get('sent_ns',more['request_ns']) < begin-error_ns
                               and end+error_ns < more['last_token_ns'])
        tap['during_tokens']=tap['during_request'] and more['first_token_ns'] < begin-error_ns
    report['overlap']=any(t['during_request'] for t in report['interactions'] if t['label']!='云旅')
    report['tokens_overlap']=any(t['during_tokens'] for t in report['interactions'] if t['label']!='云旅')

