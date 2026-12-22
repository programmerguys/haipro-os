"""Skydive QA: one final spoken write -> freshly generated MDX -> independent RN window."""
from contextlib import contextmanager
from pathlib import Path
from time import monotonic, monotonic_ns as ns, sleep
import hashlib
import json
import re
import select
import subprocess as sp
import os

import ui_agent
import single_pass

HERE=Path(__file__).resolve().parent
HOST='org.haipro.liveos.floatqa'
ADB=['adb','-s','emulator-5588']
EVENT='org.haipro.liveos.ledger'


# The visual brief is shared. Delivery rules depend on which parts can still change.
_GUIDE_PARTS = {
    'single-tool': ('single-tool',),
    'author': ('author', 'single-tool'),
    'stream': ('stream',),
    'append': ('append',),
}


def primitive_guide(assets):
    """Keep MDX authors and the static style expander on one vocabulary."""
    tokens = json.loads((assets / 'primitives.json').read_text())
    sizes = '、'.join(f"{name}({style['fontSize']}dp)" for name, style in tokens['type'].items())
    paint = ' '.join(tokens['paint'])
    return '\n'.join((
        'Text 字阶可选 ' + sizes + '。文字已自动处理行高与安卓内边距。',
        '配色 ' + paint + '。Text 作用于文字；View 与 Pressable 作用于背景。'
        'ink 近黑，white 白，soft 浅灰，muted 灰，teal、coral、blue 为浅底深字，green 深绿底配白字。',
        '形状 ' + ' '.join(tokens['shape']) + '。tile 圆角内衬，pill 胶囊，disc 圆形，outline 细描边，round 全圆角，bar 细条。',
        '空间 ' + ' '.join(tokens['flow']) + '。inset 侧边留白，stack 间距16，tight 间距5，roomy 间距24，'
        'row 水平排布间距12，center 居中，between 两端均分，grow 子项占剩余空间。'
    ))


def component_guide(assets):
    catalog = json.loads((assets / 'components.json').read_text())
    return '\n'.join(
        ('[内置交互] ' if spec.get('local') else '') + name + '(' + ', '.join(k + ':' + v for k, v in spec['props'].items()) + ') ' + spec['hint']
        for name, spec in catalog.items()
    )


def guide_for(phase):
    assets = HERE / 'float-js'
    parts = ('mini-app', *_GUIDE_PARTS[phase])
    text = '\n\n'.join((assets / (part + '.md')).read_text().strip() for part in parts)
    return (text.replace('{{PRIMITIVES}}', primitive_guide(assets))
                .replace('{{COMPONENTS}}', component_guide(assets)))


def guard(ok,reason):
    if not ok:raise RuntimeError(reason)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def adc(*args,data=b'',timeout=12):
    p=sp.run([*ADB,*args],input=data,capture_output=True,timeout=timeout)
    guard(p.returncode==0,'FLOAT_ADB')
    return p.stdout


def target():
    guard(adc('emu','avd','name').splitlines()[0]==b'LiveOS_RN_Onboard','WRONG_EMULATOR')
    guard(b'READY' in adc('shell','test "$(getprop ro.kernel.qemu)" = 1 && test "$(am get-current-user)" = 0 && test "$(settings get secure taku_onboarding_test_mode)" = 1 && echo READY'),'NOT_QA')


def focus():
    name=adc('shell','dumpsys window displays | grep mCurrentFocus').decode()
    guard(' u0 '+EVENT+'/' in name,'NOT_LEDGER')
    return True


def from_ledger():
    focus()
    info=json.loads(adc('exec-out','run-as',EVENT,'cat','files/visible.json'))
    guard(not info['hidden'] and bool(info['rows']),'NOT_VISIBLE')
    return info


def read(name, *, raw=False):
    guard(re.fullmatch(r'[a-z.-]+',name),'BAD_PATH')
    data=adc('exec-out',f'run-as {HOST} cat files/{name} 2>/dev/null || true').decode().strip()
    if raw or not data:return data
    return json.loads(data)


def write(name,data):
    guard(re.fullmatch(r'[a-z.-]+',name),'BAD_PATH')
    if isinstance(data,str):data=data.encode()
    adc('shell','-T',f"""run-as {HOST} sh -c 'cd files && umask 077 && cat > {name}.tmp && mv {name}.tmp {name}'""",data=data)


def stop():
    adc('shell','run-as',HOST,'touch','files/stop')
    for _ in range(16):
        if not read('armed',raw=True):return
        sleep(.06)
    raise RuntimeError('WINDOW_DID_NOT_CLOSE')


def launch():
    target()
    guard(not read('armed',raw=True),'OTHER_SESSION')
    adc('shell','am','start','-W','-n',HOST+'/.MainActivity',timeout=20)
    for _ in range(50):
        if read('armed',raw=True):break
        sleep(.08)
    else:raise RuntimeError('HOST_NOT_ARMED')
    adc('shell','am','start','-W','-S','-n',EVENT+'/.MainActivity')
    sleep(.45)
    focus()


def publish(bundle, *, split=False):
    focus()
    sha=digest(bundle)
    write('split.js' if split else 'index.android.bundle',bundle)
    write('split-ready' if split else 'ready',sha)
    for n in range(150):
        if read('visible',raw=True)==sha:
            return sha
        if n%10==9:
            error=read('error',raw=True) or read('closed',raw=True)
            if error:raise RuntimeError('FLOAT_STAGE_'+(error if re.fullmatch('[A-Z0-9_]+',error) else 'FAILED'))
        sleep(.029)
    raise RuntimeError('FLOAT_NO_RECEIPT')


def tree():
    for _ in range(38):
        state=read('tree.json')
        if state and len(state.get('items',[]))>1:
            return state
        sleep(.04)
    raise RuntimeError('FLOAT_NO_TARGETS')


@contextmanager
def compiler(prefix, *, on_compile=None, turns=False):
    header=prefix.read_bytes()
    with sp.Popen(['node',HERE/'float-js/compile.mjs',prefix, *(['--turns'] if turns else [])],stdin=sp.PIPE,stdout=sp.PIPE,
                  text=True,encoding='utf8',bufsize=1) as worker:
        try:
            guard(worker.stdout.readline().strip()=='READY','COMPILE_NOT_READY')
            def build(doc):
                worker.stdin.write(json.dumps(doc,ensure_ascii=False)+'\n')
                worker.stdin.flush()
                guard(select.select([worker.stdout],[],[],12)[0],'COMPILE_TIMEOUT')
                result=json.loads(worker.stdout.readline())
                if on_compile is not None:
                    on_compile(doc, result)
                if result['issue']:return None,None,result['issue']
                bundle=header+result['module'].encode()
                guard(digest(bundle)==result['sha'],'BAD_BUNDLE')
                return bundle,result['tsx'],''
            build.header=header
            yield build
        finally:
            worker.stdin.close()
            worker.terminate()


def repair_guide(doc, issue, published):
    """Keep compiler feedback local to the defect and the existing interaction."""
    hints = ['请返回完整 MDX，保持现有任务和操作，第一行写 export function usePage() { 。']
    if published:
        hints.append('已显示的源码前缀逐字保留，只修正其余部分。')
    if '反差过低' in issue:
        hints.append('核对相邻前景与背景的明度差，只调整不清晰的文字配色，保留状态反馈。')
    if 'TS7006' in issue:
        hints.append('给无法推断类型的函数参数加符合实际用途的 JS 默认值，不写类型注解。')
    if any(code in issue for code in ('TS7034', 'TS7005', 'TS7053', 'TS2345', 'TS2538')):
        hints.append('从有具体类型的初值推断集合元素和访问键，保留所有独立状态及其初值。')
    if 'TS2686' in issue:
        hints.append('直接调用已提供的 useState，移除 React. 前缀。')
    if 'TS2322' in issue:
        hints.append('核对赋值和原生属性类型，样式用内联对象。')
        if re.search(r'\bincludeFontPadding\s*=', doc):
            hints.append('把 includeFontPadding 从 Text 属性移到 style 对象内。')
    return ''.join(hints)


def generate(request,context,build,key,channel,folder,report,*,current,live,stream=None,provider=None,one_shot=False):
    provider = ui_agent.provider if provider is None else provider
    guide=guide_for('single-tool' if getattr(stream,'single',False) else 'author')
    report.update(model=provider.MODEL,guide_hash=digest(guide.encode()),calls=[],panel=request)
    messages=[dict(role='system',content=guide),
              dict(role='user',content=json.dumps({'request':request,'visible':context},ensure_ascii=False))]
    deadline=monotonic()+30
    for n in ((1,) if one_shot else (1,2,3)):
        live()
        guard(current(),'STALE_SCREEN')
        t=dict(start_ns=ns())
        report['calls'].append(t)
        def delta(text):
            live()
            now=ns()
            t.setdefault('first_delta_ns',now)
            t['last_content_ns']=now
            t['chunks']=t.get('chunks',0)+1
            if stream: stream.feed(n,text)
        budget = 7200 if getattr(stream, 'single', False) else 4900
        params = (provider.chat_options(budget) if hasattr(provider, 'chat_options') else
                  dict(reasoning_format='hidden', reasoning_effort='medium', temperature=.12, max_completion_tokens=budget))
        raw,metrics=provider.complete(key,dict(model=provider.MODEL,stream=True,messages=messages,**params),
                                      deadline=deadline,channel=channel,on_delta=delta)
        t.update(metrics)
        doc=single_pass.decode(raw)
        (folder/f'raw-{n}.mdx').write_bytes(raw.encode())
        t['raw_sha']=digest(raw.encode())
        if doc.startswith('function usePage('):
            doc='export '+doc
            t['normalized_export']=True
        guard(ui_agent.source_ok(doc),'INVALID_SOURCE')
        (folder/f'widget-{n}.mdx').write_text(doc)
        t['mdx_sha']=digest(doc.encode())
        bundle,tsx,issue=build(doc)
        if stream and not issue:
            issue=stream.incompatible(doc)
        t.update(check_ns=ns(),issue=issue)
        if not issue:
            guard(current(),'STALE_SCREEN')
            live()
            (folder/'widget.tsx').write_text(tsx)
            report['bundle_sha']=digest(bundle)
            return bundle
        if one_shot:
            raise RuntimeError('FIRST_PASS_REJECTED')
        spot=re.search(r'MDX_PARSE L(\d+):(\d+)',issue)
        if spot and 0<int(spot[1])<=len(doc.splitlines()):
            line=doc.splitlines()[int(spot[1])-1]
            col=int(spot[2])-1
            issue+=' Check punctuation (especially missing commas) near: '+line[max(0,col-45):col+45]
        correction = repair_guide(doc, issue, bool(stream and stream.published_source))
        messages += [dict(role='assistant',content=doc),dict(role='user',content=(
            '以下是预检诊断。保留操作和视觉，'+correction+issue[:520]))]
    raise RuntimeError('FLOAT_REJECTED')
