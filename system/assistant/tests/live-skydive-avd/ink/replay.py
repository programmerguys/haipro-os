"""Run-only offline replay over the isolated group app. No credentials, network or Skydive."""
from pathlib import Path
import argparse,hashlib,json,os,re,subprocess as sp
from time import monotonic,sleep

A=['adb','-s','emulator-5588']
PKG='org.haipro.liveos.inkqa'
CHAT='org.haipro.liveos.groupqa'
HOME=Path('float-qa/one-tool').resolve()
APK=HOME/'sky-style/skyqa.apk'


def adb(*args):return sp.check_output([*A,*args],timeout=40)
def shell(*args):return adb('shell',*args).decode().strip()
def check(b,code):
    if not b:raise RuntimeError(code)
def focused():
    focus=shell('dumpsys window displays | grep mCurrentFocus')
    if (' u0 '+CHAT+'/') in focus:return True
    # While this nonfocusable activity is resumed, Android may report no
    # focused window. The original target must still be a visible app.
    if 'mCurrentFocus=null' in focus or ' u0 '+PKG+'/' in focus:
        windows=shell('dumpsys window visible-apps | grep "Window #.* u0 " || true')
        return (' u0 '+CHAT+'/') in windows and (' u0 '+PKG+'/') in windows
    return False
def appop():
    status=shell('cmd','appops','get',PKG,'SYSTEM_ALERT_WINDOW')
    m=re.search(r'SYSTEM_ALERT_WINDOW:\s*(default|allow|deny|ignore|foreground)\b',status)
    if m:return m[1]
    check('No operations' in status,'APPOP_MODE')
    return 'default'
def verify(package,path):
    installed=shell('pm','path',package)
    check(installed.startswith('package:/data/app/'),'MISSING_'+package)
    check(shell('sha256sum',installed[8:]).split()[0]==hashlib.sha256(path.read_bytes()).hexdigest(),'APK_MISMATCH_'+package)


def replay(name,out):
    trace=json.loads((HOME/name/'report.json').read_text())
    expected=[e['data'] for e in trace['events'] if e['type']=='INK_APPLIED']
    shell('am','force-stop','--user','0',PKG)
    shell('run-as',PKG,'rm','-f','files/armed','files/show','files/hide','files/replay.jsonl')
    check(focused(),'NOT_VISIBLE')
    # Only the private filenames are control signals. The APK permits three
    # specific choices whose signed assets were checked at build time.
    shell('am','start','-W','-n',PKG+'/org.haipro.liveos.skyqa.InkReplayActivity')
    end=monotonic()+6
    while monotonic()<end:
        if shell(f'run-as {PKG} cat files/armed 2>/dev/null || true')=='ready' and focused():break
        sleep(.06)
    else:raise RuntimeError('NO_REPLAY_ACTIVITY')
    check(focused(),'WRONG_BACKGROUND')
    adb('shell','-T',f"""run-as {PKG} sh -c 'cd files && printf %s {name} > show.tmp && mv show.tmp show'""")
    end=monotonic()+6
    while monotonic()<end:
        check(focused(),'NOT_TEST_CHAT')
        raw=shell(f'run-as {PKG} cat files/replay.jsonl 2>/dev/null || true')
        if raw:
            rows=[json.loads(s) for s in raw.splitlines()]
            if any(r['type']=='REPLAY_ERROR' for r in rows):
                (out/(name+'.error.jsonl')).write_text(raw+'\n')
                raise RuntimeError(rows[-1])
            draws=[json.loads(r['value']) for r in rows if r['type']=='INK_DRAW_FRAME']
            marks=[json.loads(r['value']) for r in rows if r['type']=='INK_APPLIED']
            if draws and draws[-1]['through']==len(expected):
                check(marks==expected,'INCONSISTENT_TRACE')
                sleep(.45)
                check(focused(),'WINDOW_CHANGED')
                data=adb('exec-out','screencap','-p')
                check(data.startswith(b'\x89PNG') and focused(),'BAD_SCREENSHOT')
                (out/(name+'.png')).write_bytes(data)
                (out/(name+'.jsonl')).write_text(raw+'\n')
                print(name,len(marks),'marks verified, labels',draws[-1]['labels'],flush=True)
                break
        sleep(.04)
    else:raise RuntimeError('MISSING_REPLAY_DRAW')
    shell('run-as',PKG,'touch','files/hide')
    sleep(.2)


def main():
    os.umask(0o077)
    p=argparse.ArgumentParser()
    p.add_argument('out')
    p.add_argument('--install',action='store_true')
    p.add_argument('--only',choices=['ink-01','ink-02','ink-03'])
    a=p.parse_args()
    check(re.fullmatch(r'[a-z0-9-]+',a.out),'BAD_FOLDER')
    check(adb('emu','avd','name').splitlines()[0]==b'LiveOS_RN_Onboard','BAD_AVD')
    check(shell('getprop ro.kernel.qemu')=='1' and shell('am get-current-user')=='0' and
          shell('settings get secure taku_onboarding_test_mode')=='1','NOT_QA')
    check(not shell('pidof org.haipro.liveos.skyqa || true'),'SKYDIVE_IS_ACTIVE')
    check('org.agentos.agent.home.HomeActivity' in shell('dumpsys window displays | grep mCurrentFocus'),'NOT_HOME')
    verify(CHAT,Path(__file__).resolve().parents[1]/'chat-source/build/chat-source.apk')
    if a.install:check(b'Success' in adb('install','-r','-t',str(APK)),'INSTALL')
    verify(PKG,APK)
    out=HOME/a.out
    out.mkdir(mode=0o700)
    orig=appop()
    try:
        shell('cmd','appops','set',PKG,'SYSTEM_ALERT_WINDOW','allow')
        shell('am','start','-W','-n',CHAT+'/.MainActivity')
        sleep(.62)
        for name in ([a.only] if a.only else ['ink-01','ink-02','ink-03']):
            replay(name,out)
    finally:
        shell('am','force-stop','--user','0',PKG)
        shell('am','force-stop','--user','0',CHAT)
        shell('cmd','appops','set',PKG,'SYSTEM_ALERT_WINDOW',orig)
        check(appop()==orig and not shell(f'pidof {PKG} || true') and
              not shell('pidof org.haipro.liveos.skyqa || true'),'CLEANUP')
        print('Offline; replay stopped; appops restored; skyqa OFF',flush=True)


if __name__=='__main__':main()
