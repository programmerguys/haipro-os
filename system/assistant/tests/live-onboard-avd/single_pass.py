"""A single fresh GPT OSS response. No reviewer, edits, retries or substitute document."""
from pathlib import Path
from time import monotonic, monotonic_ns as ns
import hashlib
import json
import re

import mdx_screen

GUIDE = Path(__file__).resolve().parents[2]/'assets/skills/haipro-live-os/references/single-pass.md'


def instructions():
    example=GUIDE.with_name('studio-example.mdx').read_text(encoding='utf-8').strip()
    return GUIDE.read_text(encoding='utf-8').strip()+'\n\n## Independent design reference\n'+example


def decode(raw):
    text=raw.strip()
    if text.startswith(('\x60\x60\x60mdx\n','\x60\x60\x60jsx\n','\x60\x60\x60\n')) and text.endswith('\x60\x60\x60'):
        return text.split('\n',1)[1][:-3].strip()
    return text


def generate(provider, key, event, guide, times, *, deadline, channel=None):
    if event.get("event")!="desktop" or not guide or times.get("calls"):
        raise ValueError("SINGLE_PASS_CONTRACT")
    # Keep instructions next to the request. Avoid exposing internal navigation
    # events and model-irrelevant capability flags as user-visible content.
    owner={k:event[k] for k in ('context','answers') if k in event}
    rules,marker,example=guide.partition("\n\n## Independent design reference\n")
    messages=[{"role":"system","content":rules}]
    if marker:
        messages.extend([{"role":"user","content":"桌面随手记录周末的赤岩、松针、云脊三条攀岩路线，能勾选、撤销和重新来。"},
                         {"role":"assistant","content":example}])
    messages.append(
              {"role":"user","content":json.dumps(owner,ensure_ascii=False)+
               "\n这是另一个用户的独立需求。参考前一份作品的专业程度，使用与这位用户相符的独特主题色、图案、操作和布置。不能复用山景、攀岩文字或旧页面内容。图形随实际数据变化。时钟和应用入口在桌面仍要可用。直接输出完整的 MDX。根标签 <Canvas top={props.topInset} bottom={props.bottomInset} theme='light'>，主题自行决定。器物要有细节，数据用专业原生图形，按钮用真实操作。让信息有主次，画面有独特性；从上到下充分利用可用空间。不要遗漏需求。中文。usePage 内辅助函数尽量不带参数，所有必须的参数写 JS 默认值，map 和原生回调可直接内联。不要输出解释。"})
    times.update(calls=1, model=provider.MODEL, guide_hash=hashlib.sha256(guide.encode()).hexdigest())
    raw,metrics=provider.complete(key,{"model":provider.MODEL,"stream":True,
        "reasoning_effort":"medium","reasoning_format":"hidden","max_completion_tokens":7600,
        "temperature":.18,"messages":messages},deadline=deadline,channel=channel)
    times.update(metrics)
    times['raw_hash']=hashlib.sha256(raw.encode()).hexdigest()
    return decode(raw)


def attempt(runtime, key, event, checker, *, current=lambda: True, channel=None, guide=None,
            observe=None, compile_screen=mdx_screen.compile_screen, deadline=None):
    def draft(times,deadline):
        return generate(runtime.provider,key,event,guide or instructions(),times,
                        deadline=deadline,channel=channel)
    return checked_call(runtime,event,checker,draft,action='draft',current=current,
                        deadline=deadline if deadline is not None else monotonic()+35,observe=observe,compile_screen=compile_screen)


def checked_call(runtime,event,checker,produce,*,action,current,deadline,
                 observe=None,compile_screen=mdx_screen.compile_screen,reuse=None,equivalent=None):
    """One model response followed by the same checks for both drafts and edits."""
    result=runtime.Result()
    times={'start_ns':ns()}
    mdx=issue=''
    row={'action':action,'accepted':False}
    result.rounds.append(row)
    def outcome(reason):
        if not current():
            reason='superseded'
            result.source=None
        result.stop=reason
        if observe:
            observe(row.copy(),times.copy(),mdx,issue)
        return result
    if not current():
        return outcome('superseded')
    try:
        mdx=produce(times,deadline)
        row['model_ms']=round((times['completion_ns']-times['request_ns'])/1e6)
        if not current():return outcome('superseded')
        if not runtime.source_ok(mdx):return outcome("invalid_source")
        if reuse and mdx == reuse[0] and reuse[1]:
            result.source = reuse[1]
            row.update(accepted=True,check_ms=0)
            times.update(check_ns=ns(),reused_check=True)
            return outcome('accepted')
        code,issue=compile_screen(mdx,event,deadline)
        times['compiled_ns']=ns()
        if not current():return outcome('superseded')
        if code and not issue and runtime.source_ok(code):
            report=checker(code,event,deadline)
            issue=report['issue']
            prepared = report.get('prepared',code)
            if prepared!=code:
                if (report['ok'] and not issue and equivalent and runtime.source_ok(prepared)
                        and equivalent(code,prepared,deadline)):
                    code=prepared
                    times['type_only']=True
                else:
                    issue="REQUIRES_SOURCE_CHANGE"
            if report['ok'] and not issue:
                result.source=code
                row['accepted']=True
        times['check_ns']=ns()
        row['check_ms']=round((times['check_ns']-times['completion_ns'])/1e6)
        return outcome('accepted' if result.source else 'rejected')
    except (OSError,ValueError,RuntimeError,TimeoutError) as e:
        row['failure']=str(e) if re.fullmatch('CEREBRAS_[a-zA-Z0-9_ ]+|INCOMPLETE_RESPONSE|INVALID_REVIEW_REQUEST|CHECKER_UNAVAILABLE',str(e)) else type(e).__name__
        return outcome('unavailable')

