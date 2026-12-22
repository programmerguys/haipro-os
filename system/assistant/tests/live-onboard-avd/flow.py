"""Join Home's authoritative first-run revision to the AVD's Android agy process."""
from pathlib import Path
import json
import sys
from contextlib import contextmanager
import os
import re
import subprocess as sp
import tempfile
import time
import engine
import desktop

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
WORK = ROOT / 'out/live-onboard-qa/first-boot'
SRC = WORK / 'snapshot/system/agent-app/src/liveonboard'
CHECK = ROOT / 'system/agent-app/scripts/onboard-check.mjs'
URI = 'content://org.agentos.agent.home-onboarding'

def log(action, **facts):
    print(json.dumps(dict(time=time.strftime('%H:%M:%S'), action=action, **facts)), flush=True)

def snapshot():
    engine._check_target()
    command = ('test "$(getprop sys.boot_completed)" = 1 && test "$(getprop ro.kernel.qemu)" = 1 '
               '&& test "$(settings get secure taku_onboarding_test_mode)" = 1 '
               '&& test "$(am get-current-user)" = 0 && '
               'content call --uri '+URI+' --method onboarding/live-read')
    raw = engine._adb(['shell',command]).decode()
    match = re.search(r'\bresult\s*=\s*(?=\{)',raw)
    if not match:
        raise RuntimeError('ONBOARD_NOT_READY')
    value = json.JSONDecoder().raw_decode(raw[match.end():])[0]
    if value.get('ok') is not True or type(value.get('revision')) is not int or not isinstance(value.get('state'),dict):
        raise RuntimeError('ONBOARD_READ_FAILED')
    return value

def visible():
    return b'org.agentos.agent.home.HomeActivity' in engine._adb(['shell','dumpsys window | grep mCurrentFocus'])

def event_for(state):
    answers = []
    for row in state.get('answers',[]):
        question, answer = row['question'], row['answer']
        if not (isinstance(question,str) and 0<len(question)<=180 and isinstance(answer,str) and 0<len(answer)<=420):
            raise ValueError('invalid reply')
        answers.append(dict(question=question,answer=answer))
    revised = (state.get('lastAnswer') or {}).get('answer')=='未指定'
    kind = 'initialize' if not answers else ('revised' if revised else 'answered')
    if answers and state.get('desktopRequested') is True:
        kind='desktop'
    return dict(event=kind,context={'language':'zh-CN'},answers=answers,
                capabilities=dict(touch=True,voice=False,publicImageSearch=True))

def current(ticket):
    snap = snapshot()
    return snap.get('active') is True and snap['revision']==ticket

def screen_prompt(event, *, mdx=False):
    base = ROOT/'docs/live-os/onboard'
    home = event['event'] == 'desktop'
    task = (base/('desktop.md' if home else 'agy.md')).read_text()
    module = HERE.parent / 'live-voice-edit'
    if str(module) not in sys.path:
        sys.path.insert(0,str(module))
    from os_design import design_for, read
    if mdx and home:
        return read("document.md")
    design = design_for('home' if home else 'onboarding', library=True)
    if mdx:
        # Share product intent with the direct TSX generator, not its output format.
        task, marker, _ = task.partition('## TSX' if home else '## 实现接口')
        if not marker:
            raise RuntimeError('MISSING_SCREEN_CONTRACT')
        common, targets = read('mdx.md').split('### Home\n')
        desktop_spec, setup_spec = targets.split('### Onboarding\n')
        design += '\n\n' + common + (desktop_spec if home else setup_spec)
    if not home:
        task += '\n' + (HERE/'interview.md').read_text()
    return task + '\n\n' + design + '\n'


@contextmanager
def edit_session(model_name, key_pipe=None, *, source_format='mdx', quality='fast'):
    """Opt-in GPT-OSS provider. Do not forward Android credentials or switch backends on error."""
    if quality not in {'fast','reviewed','oneshot','loop'}:
        raise ValueError('UI_QUALITY_CONFIG')
    if quality in {'oneshot','loop'} and (model_name!='gpt-oss-120b' or source_format!='mdx'):
        raise ValueError('UI_QUALITY_CONFIG')
    if model_name == 'agy':
        yield None
        return
    if model_name != 'gpt-oss-120b' or key_pipe is None or source_format not in ('mdx', 'tsx'):
        raise ValueError('UI_PROVIDER_CONFIG')
    # A pipe inherited from the launcher, never put the token on the command line.
    with os.fdopen(int(key_pipe), 'rb') as pipe:
        key = pipe.readline(4096).strip().decode('ascii')
    if not key or any(ch.isspace() for ch in key):
        raise ValueError('UI_PROVIDER_CONFIG')
    module = HERE.parent / 'live-voice-edit'
    if str(module) not in sys.path:
        sys.path.insert(0,str(module))
    import ui_agent
    from mdx_screen import MDXModel
    mdx = MDXModel(ui_agent, key) if source_format == 'mdx' else None
    with ui_agent.Checker(CHECK.with_name('live-feedback.mjs')) as checker:
        yield ScreenEditor(ui_agent, ui_agent.GPTOSS(key), checker, mdx=mdx, quality=quality)


class ScreenEditor:
    def __init__(self, runtime, model, checker, *, mdx=None, quality='fast'):
        self.quality = quality
        self.mdx = mdx
        self.runtime, self.model, self.checker = runtime, model, checker

    def run(self, event, *, work, is_current, existing=None, request='', observe=None, review=None):
        # Only send text from this one setup, no app inventory, screenshots or media.
        text_event = {name:event[name] for name in ('event', 'context', 'answers')}
        text_event['capabilities'] = dict(touch=True,voice=False,publicImageSearch=False)
        if self.mdx is not None and existing is None:
            if event['event']=='desktop' and self.quality=='loop':
                return self.mdx.loop_home(text_event,self.checker,current=is_current,observe=observe)
            if event['event']=='desktop' and self.quality=='oneshot':
                return self.mdx.single_home(text_event,self.checker,current=is_current,observe=observe)
            if event['event']=='desktop' and self.quality=='reviewed':
                return self.mdx.reviewed_home(text_event, screen_prompt(event,mdx=True),
                                              self.checker, current=is_current, work=work, observe=observe)
            return self.mdx.run(
                text_event, screen_prompt(event, mdx=True), self.checker, work,
                current=is_current, request=request, observe=observe, review=review)
        return self.runtime.run(
            text_event, screen_prompt(event), self.model, self.checker, work,
            current=is_current, existing=existing, request=request, observe=observe, review=review)


def edit_screen(editor, event, ticket):
    result = editor.run(event,work=WORK,is_current=lambda: current(ticket))
    log('editor_finished',revision=ticket,stop=result.stop,rounds=len(result.rounds),
        timings=[(r.get('model_ms'),r.get('check_ms')) for r in result.rounds])
    if result.stop=='superseded':
        return None
    if result.source is None:
        raise RuntimeError('ONBOARD_COMPOSE_FAILED')
    return result.source


def compose(event, ticket, *, allow_review=False, editor=None):
    """Validate first. A live setup can request one correction for a rejected program."""
    if editor is not None:
        return edit_screen(editor, event, ticket)
    return _compose(event, ticket, allow_review=allow_review)


def _compose(event, ticket, *, allow_review, feedback=''):
    if not current(ticket):
        return None
    flags = ['--desktop'] if event['event']=='desktop' else (['--question'] if not event['answers'] else [])
    log('generating', revision=ticket, kind=event['event'], answers=len(event['answers']), review=bool(feedback))
    prompt = screen_prompt(event)
    result = engine.generate(event, prompt + feedback)
    visual = result.get('visual',{})
    log('generated', revision=ticket, ms=result.get('ms'), images=len(visual.get('selected',[])))
    if not current(ticket):
        return None
    code = result['text']
    with tempfile.TemporaryDirectory(dir=WORK) as tmp:
        page = Path(tmp)/('GeneratedDesktop.tsx' if event['event']=='desktop' else 'Onboard.tsx')
        page.write_text(code)
        check = sp.run(['node',CHECK,'--prepare','--review',*flags,page], timeout=120,capture_output=True,text=True)
        prepared = Path(str(page) + '.prepared')
        if check.returncode == 0 and prepared.exists():
            code = prepared.read_text()
            log('compiler_normalized', revision=ticket)
    if check.returncode:
        log('preflight_failed',revision=ticket)
        if allow_review and current(ticket):
            # Only the redacted diagnostic emitted by our own checker. Never paste
            # answers, generated source, URLs or raw photo bytes into instructions.
            notes = ['上次的页面未通过预检。按同一需求重新生成完整源码，保留交互，检查所有导入与属性。']
            if 'TS2305' in check.stderr or 'TS2724' in check.stderr:
                notes.append('只使用已列出的具名导出。HitSlop、HitRect 不是控件，Rings 是复数。')
            if 'TS2322' in check.stderr or 'TS2339' in check.stderr or 'TS2741' in check.stderr:
                notes.append('检查组件的必填属性和取值。不能引用未定义的样式名。大读数用 Metric，表单用 Field，禁止空 Focus。')
            if 'TS2503' in check.stderr or 'TS2551' in check.stderr:
                notes.append('避免旧版本或 Node 类型。用 Focus 和 useElapsed 代替手写定位和定时器。')
            if '点击事件为空' in check.stderr or '可互动' in check.stderr:
                notes.append('删除占位按钮，每个入口都要处理真实的状态变更。')
            if '难以区分' in check.stderr:
                notes.append('普通文字使用默认的 ink，主操作使用 Action 默认配色，不要覆盖文字或底色。')
            return _compose(event, ticket, allow_review=False, feedback='\n' + ' '.join(notes))
        raise RuntimeError('ONBOARD_COMPOSE_FAILED')
    return code


def write_file(path, text):
    temp = path.with_suffix(path.suffix+'.new')
    temp.write_text(text)
    temp.replace(path)

def publish(ticket, code, *, personal=False):
    # No generated code is executed by the host. Only a validated program is added to the Metro tree.
    for attempt in (1,2):
        if not current(ticket):
            return False
        if not visible():
            log('waiting_for_home',revision=ticket)
            while current(ticket) and not visible():
                time.sleep(3)
            if not current(ticket):
                return False
        desk = personal and code is not None
        desktop.stage(SRC,ticket,code if desk else None)
        if not desk:
            if code is not None:
                write_file(SRC/'Generated.tsx',code)
                page = "import Page from './Generated';\n"
                component = 'Page'
            else:
                page, component = '', 'null'
            write_file(SRC/'Onboard.tsx',page+"import {guide} from './GenerationHost';\n"+
                       f"export default guide({component}, {ticket});\n")
        log('publishing',revision=ticket,attempt=attempt,error_screen=code is None)
        response = sp.run([WORK/'push.sh'],cwd=WORK,timeout=320,capture_output=True,text=True)
        try:
            info = json.loads(response.stdout.strip().splitlines()[-1])
        except (ValueError,IndexError):
            info = {}
        if (response.returncode==0 and info.get('status')=='COMMITTED' and info.get('outcome')=='cut'
                and info.get('pidBefore') and info['pidBefore']==info.get('pidAfter') and info.get('firstFrameMs') is not None):
            if not current(ticket):
                return False
            if desk:
                # Still on the waiting page. Keep that surface until the real Home has this signed revision.
                if not visible():
                    return False
                engine._check_target()
                desktop.activate(engine._adb,ticket)
                write_file(WORK/'delivered.json',json.dumps({'revision':ticket,'buildId':info['buildId'],'desktop':True}))
                log('desktop_entered',revision=ticket)
                return True
            write_file(WORK/'delivered.json',json.dumps({'revision':ticket,'buildId':info['buildId']}))
            log('visible' if code is not None else 'retry_available',revision=ticket,ms=info['firstFrameMs'])
            return True
        log('cut_not_confirmed',outcome=info.get('outcome','build_error'),revision=ticket)
        time.sleep(3)
    raise RuntimeError('ONBOARD_PUSH_FAILED')

def delivered():
    try:
        item = json.loads((WORK/'delivered.json').read_text())
        active = json.loads(engine._adb(['shell','su 0 cat /data/data/org.agentos.agent/files/hot_slots/active_slot.json']))
        if active.get('status')=='COMMITTED' and active['launch']['buildId']==item['buildId']:
            return item['revision']
    except (OSError,KeyError,ValueError,RuntimeError):
        pass
    return -1

def run():
    import fcntl
    os.umask(0o077)
    with (WORK/'run.lock').open('a') as lock:
        try:
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:
            return
        (WORK/'pid').write_text(str(os.getpid()))
        with edit_session(os.environ.get('LIVEOS_UI_MODEL','agy'),
                          os.environ.get('LIVEOS_CEREBRAS_KEY_FD'),
                          source_format=os.environ.get('LIVEOS_UI_FORMAT','mdx'), quality=os.environ.get('LIVEOS_UI_QUALITY','fast')) as editor:
            if editor is None:
                engine.prepare()
            _serve(editor)


def _serve(editor=None):
    last = None
    pending_revision = None
    source = None
    offline = False
    failures = 0
    while True:
        try:
            snap = snapshot()
            if not snap['active']:
                log('inactive')
                return
            if last is None:
                last = delivered()
                log('connected',revision=snap['revision'],shown=last)
            offline = False
            ticket = snap['revision']
            if last==ticket or not visible():
                time.sleep(2)
                continue
            event = event_for(snap['state'])
            personal = event['event']=='desktop'
            # A brief disconnect or failed delivery can revisit the same revision.
            # Retry delivery with the exact candidate; never purchase another draft.
            if pending_revision != ticket:
                pending_revision, source = ticket, None
                try:
                    source = compose(event,ticket,allow_review=True,editor=editor)
                except (RuntimeError,sp.TimeoutExpired,ValueError):
                    source = None
            try:
                if current(ticket) and publish(ticket, source, personal=personal):
                    last = ticket
                    failures = 0
                    if personal and source is not None:
                        return
            except (RuntimeError,sp.TimeoutExpired):
                if not personal or not current(ticket):
                    raise
                log('desktop_retry',revision=ticket)
                if publish(ticket,None):
                    last=ticket
        except (OSError,RuntimeError,ValueError,sp.SubprocessError,KeyError) as error:
            if not offline:
                log('waiting',reason=type(error).__name__)
            last = None
            offline = True
            failures += 1
            time.sleep(min(12,2+failures))

if __name__=='__main__':
    run()
