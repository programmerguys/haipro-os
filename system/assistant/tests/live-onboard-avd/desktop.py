"""Bind a compiled Home program to the Android onboarding revision. No software catalogue or preset view."""
import json
import re
import shlex
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parents[3]
APP = ROOT/'system/agent-app/src'
HOME = 'content://org.agentos.agent.home'
SETUP = 'content://org.agentos.agent.home-onboarding'


def atomic(path, text):
    temp = path.with_suffix(path.suffix+'.new')
    temp.write_text(text)
    temp.replace(path)


def stage_kit(app):
    """Ship exactly the same library that the generated source was typechecked with."""
    target = app/'livekit'
    target.mkdir(exist_ok=True)
    for origin in sorted((APP/'livekit').iterdir()):
        if origin.suffix not in ('.ts', '.tsx') or '.test.' in origin.name:
            continue
        dest = target/origin.name
        if not dest.exists() or origin.read_bytes() != dest.read_bytes():
            atomic(dest, origin.read_text())


def stage(src, ticket, code=None):
    """Link a checked TSX module into this test snapshot, without rewriting its UI."""
    if type(ticket) is not int or ticket < 0:
        raise ValueError('Invalid revision')
    stage_kit(src.parent)
    home = src.parent/'livehome'
    for folder, names in [(src, ('contract.ts','OnboardSurface.tsx','GenerationHost.tsx','guided.ts')),
                          (home, ('LiveHomeRoot.tsx','PersonalDesktop.tsx','desktopContract.ts'))]:
        for name in names:
            origin = APP/folder.name/name
            atomic(folder/name, origin.read_text())
    if code is None:
        atomic(home/'desktopProgram.ts', (APP/'livehome/desktopProgram.ts').read_text())
        (home/'GeneratedDesktop.tsx').unlink(missing_ok=True)
        return
    atomic(home/'GeneratedDesktop.tsx', code)
    atomic(home/'desktopProgram.ts',
           "import Program from './GeneratedDesktop';\n"
           f"export const personalProgram = {{Program, revision: {ticket}, scope: 'home-{ticket}'}};\n")
    # Keep the real setup mounted until the signed bundle has committed and Home is armed.
    atomic(src/'Onboard.tsx', "import {guide} from './GenerationHost';\nexport default guide(null, -1);\n")
    (src/'Generated.tsx').unlink(missing_ok=True)


def call(adb, uri, method, args):
    command = shlex.join(['content','call','--uri',uri,'--method',method,'--arg',
                          json.dumps(args,separators=(',',':'),ensure_ascii=False)])
    raw = adb(['shell',command]).decode()
    mark = re.search(r'\bresult\s*=\s*(?=\{)',raw)
    if not mark:
        raise RuntimeError('DESKTOP_PROVIDER_UNAVAILABLE')
    reply = json.JSONDecoder().raw_decode(raw[mark.end():])[0]
    if reply.get('ok') is not True:
        raise RuntimeError('DESKTOP_PROVIDER_REFUSED')
    return reply.get('result',reply)

# The QA Home APK uses the desktop switch as the master switch. When it was off, keep
# unrelated surfaces native. Never remove a pre-existing opt-out or re-arm a tripped breaker.
OPT_OUT = ('live_control_center_off','live_lock_canvas_off','live_sys_apps_off')
MASTER = 'live_home_surface'


def _files(adb, command):
    script = 'set -e; cd /data/user/0/org.agentos.agent/files; '+command
    return adb(['shell', 'su 0 sh -c '+shlex.quote(script)]).decode().strip()


def _arm(adb):
    return _files(adb, 'if [ ! -e live_home_surface ]; then '
        'u=$(stat -c %u .); ctx=$(stat -c %C .); for f in '+' '.join((*OPT_OUT,MASTER))+'; do '
        'if [ ! -e "$f" ]; then touch "$f"; echo "$f"; chown "$u:$u" "$f"; chcon "$ctx" "$f"; fi; '
        'done; fi').splitlines()


def _mode(adb, value, before):
    if before['mode']==value:
        return before
    response=call(adb,HOME,'mode',dict(value=value,revision=before['revision']))
    if response.get('mode')!=value:
        raise RuntimeError('DESKTOP_MODE_FAILED')
    return response


def activate(adb, ticket):
    """Finish a confirmed request only after hotpush committed. The native CAS is authoritative."""
    def check():
        snap=call(adb,SETUP,'onboarding/live-read',{})
        if (snap.get('active') is not True or snap.get('revision')!=ticket or
                snap.get('state',{}).get('desktopRequested') is not True or not snap['state'].get('answers')):
            raise RuntimeError('DESKTOP_STALE')
    check()
    previous=call(adb,HOME,'status',{})
    changed=None
    created=[]
    try:
        created=_arm(adb)
        changed=_mode(adb,'classic',previous)
        check()
        result=call(adb,SETUP,'onboarding/live-enter',{'expectedRevision':ticket})
        if result['active'] or result['revision']!=ticket:
            raise RuntimeError('DESKTOP_NOT_ENTERED')
    except Exception:
        # Recover a lost acknowledgement without undoing a completed switch.
        actual=call(adb,SETUP,'onboarding/live-read',{})
        if actual.get('active') is False and actual.get('revision')==ticket and changed is not None:
            return
        if created:
            _files(adb,'rm -f '+' '.join(f for f in created if f in (*OPT_OUT,MASTER)))
        if changed is not None and previous['mode']!='classic':
            _mode(adb,previous['mode'],changed)
        raise
