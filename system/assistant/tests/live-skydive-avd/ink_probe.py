"""One measured, opt-in Skydive ink session over the synthetic Android group.

No phone input, chat access, real microphone, external app or fallback marks.
Run from the prepared skydive-loop scratch directory. The --install option
updates the signed QA companion in place, preserving its test login.
"""
from contextlib import closing, contextmanager, suppress
from pathlib import Path
from threading import Event, Thread
from time import monotonic_ns, sleep
import argparse
import hashlib
import json
import os
import re
import secrets
import select
import signal
import struct
import subprocess

import active_account
import bridge
import float_runtime as f
import liveui
from aa_demo import CHAT_PACKAGE, check_artifact

DEFAULT='请在群聊上直接用笔画圈，圈住晚饭和车费两笔金额，每个圈旁边分别写出对应的人均金额。不要打开工具。'
SKY=Path(__file__).resolve().parent
PKG=bridge.PACKAGE


def focus():
    check=f.adc('shell','dumpsys window displays | grep mCurrentFocus').decode()
    f.guard(' u0 '+CHAT_PACKAGE+'/' in check,'NOT_TEST_CHAT')


def lease(sky):
    focus()
    f.guard(sky.single('inkFocus',target=CHAT_PACKAGE)['type']=='INK_FOCUS','LEASE')


@contextmanager
def live_target(sky):
    stop,lost=Event(),Event()
    lease(sky)
    def watch():
        while not stop.wait(.25):
            try:
                lease(sky)
            except Exception:
                lost.set()
                with suppress(Exception):sky.single('stop')
                break
    watcher=Thread(target=watch,daemon=True)
    watcher.start()
    try:
        yield lost
    finally:
        stop.set()
        watcher.join(4)


@contextmanager
def film(folder,lost):
    remote='/data/local/tmp/ink-'+secrets.token_hex(10)+'.mp4'
    command=f'umask 077; test ! -e {remote} || exit 1; echo $$; exec screenrecord --bit-rate 14000000 --time-limit 65 {remote}'
    recorder=subprocess.Popen([*f.ADB,'shell','-T',command],stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
    pid=None
    try:
        try:
            f.guard(select.select([recorder.stdout],[],[],6)[0],'RECORDER_TIMEOUT')
            pid=int(recorder.stdout.readline().strip())
            f.guard(pid>1,'RECORDER_PID')
            sleep(.54)
            f.guard(recorder.poll() is None,'RECORDER_START')
            yield
            f.guard(recorder.poll() is None,'RECORDER_ENDED')
        finally:
            if pid and recorder.poll() is None:
                f.adc('shell',f'test "$(cat /proc/{pid}/comm)" = screenrecord && '
                    f'tr "\\000" "\\n" < /proc/{pid}/cmdline | grep -Fxq {remote} && kill -INT {pid}')
            recorder.communicate(timeout=22)
        if not lost.is_set():
            data=f.adc('exec-out','cat',remote,timeout=25)
            f.guard(data[4:8]==b'ftyp' and b'moov' in data and b'mdat' in data,'INCOMPLETE_MP4')
            (folder/'screen.mp4').write_bytes(data)
    finally:
        if pid:f.adc('shell','rm','-f',remote)


def appop():
    line=f.adc('shell',f'cmd appops get {PKG} SYSTEM_ALERT_WINDOW').decode()
    match=re.search(r'SYSTEM_ALERT_WINDOW:\s*(default|allow|deny|ignore|foreground)\b',line)
    if match:return match[1]
    f.guard('No operations' in line,'UNKNOWN_APPOP')
    return 'default'


def capture(path):
    focus()
    data=f.adc('exec-out','screencap','-p')
    focus()
    f.guard(data.startswith(b'\x89PNG'),'BAD_PNG')
    path.write_bytes(data)
    return data


def same_image(a,b):
    import io
    from PIL import Image
    def body(data):
        im=Image.open(io.BytesIO(data))
        f.guard(im.size==(1080,2424) and im.format=='PNG','IMAGE_SIZE')
        return im.convert('RGB').crop((0,72,1080,2424)).tobytes()
    return body(a)==body(b)


def measure(opts,folder,report):
    if opts.pcm:
        pcm=opts.pcm.read_bytes()
    else:
        import hybrid_audio
        report['spoken']=opts.say or DEFAULT
        pcm=hybrid_audio.pcm(report['spoken'])
    f.guard(0<len(pcm)<=2880000 and len(pcm)%2==0,'INVALID_S16LE')
    (folder/'speech.pcm').write_bytes(pcm)
    report['pcm_sha256']=hashlib.sha256(pcm).hexdigest()
    identity=active_account.email()
    f.guard(identity=='hi@cyberpoetai.com','PERSONAL_ONLY')
    with bridge.companion() as sky:
        f.guard(sky.single('matches',identity=identity)['matches'],'WRONG_ACCOUNT')
        f.adc('shell','am','start','-W','-n',CHAT_PACKAGE+'/.MainActivity')
        sleep(.65)
        png=capture(folder/'chat.png')
        ctx=json.loads(f.adc('exec-out','run-as',CHAT_PACKAGE,'cat','files/visible.json'))
        f.guard(not ctx['hidden'] and len(ctx['members'])==4 and len(ctx['rows'])==3,'NOT_SYNTHETIC_CHAT')
        if opts.png:
            supplied=opts.png.read_bytes()
            f.guard(same_image(supplied,png),'STALE_IMAGE')
            png=supplied
        (folder/'input.png').write_bytes(png)
        events=report['events']
        def put(evt):
            e=dict(type=evt['type'],ms=evt['ms'],ns=evt['ns'],host_ns=monotonic_ns())
            kind=e['type']
            if kind in ('INK_MAP','INK_APPLIED','INK_DRAW_FRAME','INK_COMMAND','INK_CLOSED'):
                e['data']=json.loads(evt['text'])
            elif kind in ('INK_STATUS_LABEL','INK_OTHER','RTC_AUDIO_END','INK_REJECTED','RESULT','MEDIA_ERROR','CONNECT_ERROR','VIDEO_ERROR'):
                e['text']=evt.get('text','')[:320]
            events.append(e)
            if kind not in ('COMMAND','INK_FOCUS'):print(kind,e['ms'],flush=True)
        with live_target(sky) as lost, closing(sky.events('prepare',png=png,ink=True)) as channel:
            try:
                for e in channel:
                    put(e)
                    if e['type']=='READY':break
                else:raise RuntimeError('NO_READY')
                with film(folder,lost):
                    lease(sky)
                    put(channel.send(pcm))
                    for e in channel:
                        put(e)
                        if e['type']=='INK_DRAW_FRAME' and e.get('text'):
                            n=json.loads(e['text'])['through']
                            capture(folder/('mark-%03d.png'%n))
                    sleep(.42)
                f.guard(not lost.is_set(),'TARGET_LOST')
            finally:
                if not events or events[-1]['type']!='DONE':
                    with suppress(Exception):sky.single('stop')
        kinds=[e['type'] for e in events]
        report['complete']=all(k in kinds for k in ('SPEECH_END','RTC_AUDIO_END','INK_APPLIED','INK_DRAW_FRAME','INK_FINISHED','INK_CLOSED','DONE'))


def stop(signum,frame):raise KeyboardInterrupt()


def main():
    os.umask(0o077)
    ap=argparse.ArgumentParser()
    ap.add_argument('name')
    ap.add_argument('--install',action='store_true')
    ap.add_argument('--png',type=Path,help='optional same fixture capture only')
    x=ap.add_mutually_exclusive_group()
    x.add_argument('--say')
    x.add_argument('--pcm',type=Path,help='synthetic signed little-endian mono 48000 Hz')
    opts=ap.parse_args()
    f.guard(re.fullmatch('[a-z0-9-]+',opts.name),'BAD_NAME')
    f.guard(f.ADB[-1]==bridge.ADB[-1]=='emulator-5588','WRONG_DEVICE')
    f.target()
    check_artifact(CHAT_PACKAGE,SKY/'chat-source/build/chat-source.apk')
    f.guard(not f.adc('shell','pidof '+PKG+' || true').strip(),'OTHER_VOICE_SESSION')
    f.guard(not f.read('armed',raw=True),'OTHER_FLOAT_SESSION')
    liveui._target()
    root=Path('float-qa/one-tool').resolve()
    apk=root/'sky-current/skyqa.apk'
    folder=root/opts.name
    folder.mkdir(mode=0o700)
    state=dict(complete=False,events=[])
    for sig in (signal.SIGHUP,signal.SIGTERM):signal.signal(sig,stop)
    with liveui._lock():
        if opts.install:
            f.guard(b'Success' in f.adc('install','-r','-t',str(apk),timeout=48),'INSTALL_FAILURE')
        check_artifact(PKG,apk)
        mode=appop()
        try:
            if mode!='allow':f.adc('shell',f'cmd appops set {PKG} SYSTEM_ALERT_WINDOW allow')
            f.guard(appop()=='allow','APPOP')
            measure(opts,folder,state)
        finally:
            try:
                f.adc('shell',f'am force-stop --user 0 {PKG}; am force-stop --user 0 {CHAT_PACKAGE}; cmd appops set {PKG} SYSTEM_ALERT_WINDOW {mode}')
                state['appop_restored']=appop()==mode
                state['sky_stopped']=not f.adc('shell','pidof '+PKG+' || true').strip()
                state['no_forwards']=b'skyqa' not in f.adc('forward','--list')
                state['no_service']=b'ServiceRecord' not in f.adc('shell','dumpsys activity services '+PKG)
                state['no_overlay']=b'SkyInk QA' not in f.adc('shell','dumpsys window windows | grep "SkyInk QA" || true')
                print('cleanup', {k:v for k,v in state.items() if type(v) is bool},flush=True)
            finally:
                (folder/'report.json').write_text(json.dumps(state,ensure_ascii=False,indent=2))
            f.guard(all(state.get(k) for k in ('appop_restored','sky_stopped','no_forwards','no_service','no_overlay')),'CLEANUP_FAILED')
    f.guard(state['complete'],'NO_CONFIRMED_INK')


if __name__=='__main__':main()
