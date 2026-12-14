"""Join Home's authoritative first-run revision to the AVD's Android agy process."""
from pathlib import Path
import json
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

def compose(event, ticket):
    personal = event['event']=='desktop'
    prompt = ((ROOT/'docs/live-os/onboard/desktop.md').read_text() if personal else
              (ROOT/'docs/live-os/onboard/agy.md').read_text()+'\n'+(HERE/'interview.md').read_text())
    flags = ['--desktop'] if personal else (['--question'] if not event['answers'] else [])
    tip = ''
    for attempt in (1,2):
        if not current(ticket):
            return None
        log('generating', revision=ticket, kind=event['event'], answers=len(event['answers']), attempt=attempt)
        try:
            result = engine.generate(event,prompt+tip)
        except RuntimeError as error:
            code=str(error)
            log('engine_error',code=code if re.fullmatch(r'(AGY|ONBOARD)_[A-Z_]+',code) else 'unknown')
            time.sleep(2)
            continue
        visual = result.get('visual',{})
        log('generated',revision=ticket,ms=result.get('ms'),images=len(visual.get('selected',[])))
        if not current(ticket):
            return None
        code = result['text']
        with tempfile.TemporaryDirectory(dir=WORK) as tmp:
            page = Path(tmp)/('GeneratedDesktop.tsx' if personal else 'Onboard.tsx')
            page.write_text(code)
            check = sp.run(['node',CHECK, *flags,page],
                           timeout=120,capture_output=True,text=True)
        if check.returncode==0:
            return code
        log('preflight_failed',revision=ticket)
        tip='\n上次没有通过 RN 静态检查。重新写一份简短、完整、严格类型正确的 TSX。'+check.stderr[:280]
    raise RuntimeError('ONBOARD_COMPOSE_FAILED')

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
    lock = (WORK/'run.lock').open('a')
    try:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:
        return
    (WORK/'pid').write_text(str(os.getpid()))
    engine.prepare()
    last = None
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
            try:
                source = compose(event,ticket)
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
