"""Original Artwork component -> complete Home -> at most one evidence-driven correction."""
import hashlib
import json
import re
from time import monotonic, monotonic_ns

import loop_feedback
import mdx_screen
import single_pass

REFS = single_pass.GUIDE.parent


def prompts():
    # A drawing study goes to the illustrator only. The page sees its own artwork.
    native = (REFS/'home-bindings.md').read_text().strip()
    study = (REFS/'home-etching.mdx').read_text().strip()
    guides = {name: (REFS/file).read_text().strip() + '\n\n' + (study if name == 'design' else native)
            for name,file in [('design','home-art.md'),('compose','home-compose.md'),
                              ('repair','agent-loop.md')]}
    guides['compose'] += '\n\n## Independent study (never ship this screen)\n' + (REFS/'home-composition-study.mdx').read_text().strip()
    return guides


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def _message(role, text):
    return dict(role=role, content=text)


def request(provider, key, channel, action, guide, messages, times, deadline):
    times.update(calls=1, model=provider.MODEL, guide_hash=digest(guide))
    guide,marker,study=guide.partition('\n\n## Independent study (never ship this screen)\n')
    if marker:
        messages=[_message('user','独立练习。手冲计量，记录三次注水。已定义 Artwork，参数有 level 和 size。请续写代码。'),
                  _message('assistant',study),*messages]
    raw, metrics = provider.complete(key, {
        'model':provider.MODEL, 'stream':True, 'reasoning_format':'hidden',
        'reasoning_effort':'medium', 'max_completion_tokens':5300 if action=='design' else 9200,
        'temperature':{'design':.52, 'compose':.23, 'repair':.1}[action],
        'messages':[_message('system',guide), *messages],
    }, deadline=deadline, channel=channel)
    times.update(metrics)
    times['raw_hash']=digest(raw)
    return single_pass.decode(raw)


def run(runtime, key, event, checker, *, current, observe=None, channel=None):
    """Never display a partial component, an unchecked revision, or an expired request."""
    if event.get('event') != 'desktop' or runtime.provider.MODEL != 'gpt-oss-120b':
        raise ValueError('LOOP_CONFIG')
    result = runtime.Result()
    deadline = monotonic()+35
    guides = prompts()
    owner = {k:event[k] for k in ('context','answers') if k in event}
    task = _message('user','当前独立任务，只实现这位用户的需求。\n'+json.dumps(owner,ensure_ascii=False))

    def end(stop):
        if stop=='superseded' or not current():
            result.source=None
            stop='superseded'
        result.stop=stop
        return result

    if not current():
        return end('superseded')
    row = dict(action='design',accepted=False)
    result.rounds.append(row)
    times = dict(start_ns=monotonic_ns())
    artwork = ''
    try:
        artwork=request(runtime.provider,key,channel,'design',guides['design'],[task],times,deadline)
        row['model_ms']=round((times['completion_ns']-times['request_ns'])/1e6)
        row['check_ms']=0
    except (OSError,ValueError,RuntimeError,TimeoutError) as exc:
        row['failure']=str(exc) if re.fullmatch(r'CEREBRAS_\d+_\w+|INCOMPLETE_RESPONSE',str(exc)) else type(exc).__name__
    if observe:
        observe(row.copy(),times.copy(),artwork,'')
    if not artwork or not runtime.source_ok(artwork):
        return end('unavailable')
    messages=[task,_message('assistant',artwork),_message('user',
        'Artwork 已保存。请接着写 usePage 和整个 Canvas。实际调用 Artwork，不要再次声明它。'
        '学习独立练习的完成度，使用当前 Artwork 的参数和颜色。按当前主题重构版面。让有质感的背景、易读的标题和有用的状态、按下反馈与主视觉组成完整一屏。'
        '示例中的事实不属于这个用户，当前需求优先。用足手机高度，页面根容器使用 flex:1 或 ScrollView flexGrow:1。'
        '重要信息不能集中在角落，主体要清晰可见。每个操作都能用。检查用户所有初始状态，特别是已完成的部分。只输出要追加的代码。')]
    compiled=None
    document=issue=''

    def compile_current(text, evt, until):
        nonlocal compiled
        compiled, diagnostic=mdx_screen.compile_screen(text,evt,until)
        return compiled,diagnostic

    def capture(row, stamps, text, diagnostic):
        nonlocal document,issue
        document,issue=text,diagnostic
        if observe:
            observe(row, stamps, text, diagnostic)

    for action in ('compose','repair'):
        if not current() or monotonic()>=deadline:
            return end('retained' if result.source else 'unavailable')
        def produce(stamps, until):
            block=request(runtime.provider,key,channel,action,guides[action],messages,stamps,until)
            if not block:
                return ''
            if not re.search(r'export\s+function\s+Artwork\b',block):
                return artwork+'\n\n'+block
            return block

        candidate=single_pass.checked_call(
            runtime,event,checker,produce,action=action,current=current,deadline=deadline,
            observe=capture,compile_screen=compile_current,reuse=(document,result.source),
            equivalent=loop_feedback.equivalent)
        result.rounds.extend(candidate.rounds)
        if candidate.stop=='superseded':
            return end('superseded')
        if candidate.source:
            result.source=candidate.source
        if action=='repair' or candidate.stop not in {'accepted','rejected'}:
            if candidate.source:
                return end('accepted')
            return end('retained' if result.source else candidate.stop)
        if not current():
            return end('superseded')
        if not runtime.source_ok(document):
            return end('rejected')
        if issue:
            evidence=loop_feedback.syntax(issue, compiled)
            evidence.insert(0,re.sub(r' L\d+(?::\d+)?|\[jsx:\d+-\d+\]','',issue)
                            if 'TS' in issue else issue)
        elif result.source:
            evidence=loop_feedback.risks(document,compiled,deadline)
        else:
            return end('rejected')
        if not evidence:
            return end('accepted')
        messages=[task,_message('assistant',document),_message('user',
            '根据下列检查修订原文。不需要修改 Artwork 时，从 export function usePage 开始输出，系统保留 Artwork。若必须修改 Artwork，则输出整个文件。保留所有视觉细节和动作。\n'+'\n'.join(evidence)[:1800])]
    raise AssertionError('unreachable')
