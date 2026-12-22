"""Single-panel AVD benchmark, fresh generation on native tap."""
import argparse
from contextlib import contextmanager,ExitStack,closing
import json
import os
from pathlib import Path
import re
import secrets
import select
import subprocess as sp
from time import monotonic_ns as ns,sleep
import float_runtime as f
import tool_stream as stream
import skydive_float as sf
import active_account,bridge,early,fast_lane,liveui

@contextmanager
def touches():
    check='settings get system show_touches'
    old=f.adc('shell',check).strip().decode('ascii')
    f.guard(old in ('0','1','null'),'Unexpected touch setting')
    try:
        if old!='1':f.adc('shell','settings put system show_touches 1')
        f.guard(f.adc('shell',check).strip()==b'1','Touch indicator off')
        yield
    finally:
        cmd='settings delete system show_touches' if old=='null' else 'settings put system show_touches '+old
        if old!='1':f.adc('shell',cmd)
        f.guard(f.adc('shell',check).strip().decode('ascii')==old,'Restore touch indicator')
        print('show_touches restored',old)


@contextmanager
def film(name):
    path='/data/local/tmp/floatqa-'+secrets.token_hex(12)+'.mp4'
    movie=out/(name+'.mp4')
    f.focus()
    command=f'umask 077; test ! -e {path} || exit 1; echo $$; exec screenrecord --bit-rate 14000000 --time-limit 96 {path}'
    recorder=sp.Popen([*f.ADB,'shell','-T',command],stdin=sp.DEVNULL,stdout=sp.PIPE,stderr=sp.PIPE)
    pid=None
    try:
        try:
            f.guard(select.select([recorder.stdout],[],[],4)[0],'Recorder start timeout')
            line=recorder.stdout.readline().strip()
            f.guard(line.isdigit() and int(line)>1,'Recorder PID')
            pid=int(line)
            sleep(.34)
            f.guard(recorder.poll() is None,'Recorder stopped on start')
            yield
            f.guard(recorder.poll() is None,'Recorder timed out')
        finally:
            try:
                if pid and recorder.poll() is None:
                    # Signal only this screenrecord process, never a matching name or process group.
                    f.adc('shell',f'test "$(cat /proc/{pid}/comm)" = screenrecord && '
                          f'tr "\\000" "\\n" < /proc/{pid}/cmdline | grep -Fxq {path} && kill -INT {pid}')
            finally:
                try:
                    _,err=recorder.communicate(timeout=26)
                    if err:print('Recorder:',err.decode(errors='replace')[:220])
                except sp.TimeoutExpired:
                    recorder.terminate()
                    recorder.wait(4)
                    raise
        data=f.adc('exec-out','cat',path,timeout=25)
        f.guard(data[4:8]==b'ftyp' and b'moov' in data and b'mdat' in data,'Incomplete MP4')
        tmp=movie.with_suffix('.pending')
        tmp.write_bytes(data)
        tmp.replace(movie)
        print('Saved',movie,len(data))
    finally:
        if pid:f.adc('shell','rm','-f',path)


def save():
    (out/'result.json').write_text(json.dumps(r,ensure_ascii=False,indent=2))
def grab(name):
    f.focus()
    (out/(name+'.png')).write_bytes(f.adc('exec-out','screencap','-p'))
def stop():
    f.adc('shell','am force-stop --user 0 org.haipro.liveos.skyqa')
    r['sky_stopped']=not f.adc('shell','pidof org.haipro.liveos.skyqa || true').strip()
    f.guard(r['sky_stopped'],'SKY_RUNNING')
def ask():
    import hybrid_audio
    email=active_account.email()
    f.guard(email=='hi@cyberpoetai.com','PERSONAL_ONLY')
    phrase='把这三笔费用做成一个群聊平摊工具。先让我勾选小夏坐没坐车，实时算好四个人的总账，显示谁转谁多少钱。只放一个入口。'
    pcm=hybrid_audio.pcm(phrase)
    r['spoken']=phrase
    voice=early.Voice(True)
    try:
        with bridge.companion() as sky:
            f.guard(sky.single('matches',identity=email)['matches'],'ACCOUNT_MISMATCH')
            f.adc('shell','am','start','-W','-S','-n',f.EVENT+'/.MainActivity')
            sleep(.4)
            ctx=f.from_ledger()
            png=f.adc('exec-out','screencap','-p')
            (out/'screen.png').write_bytes(png)
            def emit(evt):
                voice.emit(evt)
                print(evt['type'],flush=True) if evt['type'] in ('READY','SPEECH_END','FINAL_REQUESTED','PANEL','DONE') else None
            call=sky.run(pcm,early=True,target_check=f.focus,overlay=True,multi=False)
            try:
                call.prepare(png,emit);call(png,emit)
            finally:call.close()
        f.guard(voice.audible and voice.ended and voice.done,'RTC_FAIL')
        text=voice.take(timeout=0)
        print(text[:500],flush=True)
        req,button=sf.decision(text)
        r.update(request=req,trigger=button,context=ctx)
        (out/'intent.json').write_text(json.dumps(dict(request=req,trigger=button,context=ctx),ensure_ascii=False))
    finally:
        r['voice']=voice.snapshot()
        voice.release()
        stop()
        f.adc('shell','am force-stop --user 0 '+f.EVENT)
        save()

pipe=None
def tap(x,y,tag):
    ts=ns()
    r['actions'].append(dict(tag=tag,host_ns=ts,x=round(x),y=round(y)))
    pipe.stdin.write(('cmd input tap %d %d'%(round(x),round(y))).encode()+bytes([10]))
    pipe.stdin.flush()
def buttons(ev):
    return [i for i in ev['tree']['items'] if i['type']=='button' and '收起' not in i['label'] and not i['disabled'] and i['w']>10 and i['h']>10]
def target(ev,action):
    frm=ev['frame']
    x,y=[frm[c]+(action[c]+action[k]/2)*frm['density'] for c,k in [('x','w'),('y','h')]]
    assert frm['x']<x<frm['x']+frm['w'] and frm['y']<y<frm['y']+frm['h']
    return x,y
def interact(lane,grp,ctx):
    global pipe
    pipe=sp.Popen([*f.ADB,'shell','-T','sh'],stdin=sp.PIPE,stdout=sp.DEVNULL,stderr=sp.DEVNULL)
    lane.wait(lambda e:e['type']=='tree' and e['tree']['revision']==0,timeout=8)
    r['sync1']=lane.samples(18)
    grp.prime_connection(0)
    f.guard(f.from_ledger()==ctx and not r['widgets'][0]['calls'],'INVALID_PRECONDITION')
    grab('screen')
    with film('sample'):
        try:
            sleep(.78)
            b=r['buttons'][0]
            tap(b['x']+b['w']/2,b['y']+b['h']/2,'open')
            lane.wait(lambda e:e['type']=='selection' and e['index']==0)
            ev=lane.wait(lambda e:e['type']=='tree' and e['tree']['revision']>0 and
                          (buttons(e) or e['tree'].get('failed')),timeout=36)
            if buttons(ev):
                b=buttons(ev)[0]
                coord=target(ev,b)
                tap(*coord,'early')
                r['early_button']=b['label']
            else:raise RuntimeError('No controls')
            f.guard(grp.activate(timeout=3)==0,'NO_TOOL')
            sleep(.94)
            grab('early')
            now=next(e for e in reversed(lane.events) if e['type']=='tree')
            print('VISIBLE',[(i['label']) for i in now['tree']['items']],flush=True)
            if buttons(now):
                b=buttons(now)[0]
                tap(*target(now,b),'reverse')
            sleep(1.2)
            grab('full')
            sleep(.93)
            now=next(e for e in reversed(lane.events) if e['type']=='tree')
            close=next(i for i in now['tree']['items'] if i['label']=='收起浮层')
            tap(*target(now,close),'close')
            sleep(.45)
            l=f.read('layer.json')
            tap(l['x'],l['y'],'fold')
            sleep(.85)
            r['completed']=True
        except Exception as e:
            r['failure']=str(e)[:140]
            print('ERROR',type(e).__name__,r['failure'],grp.error,flush=True)
            grab('error')
            sleep(.4)
        finally:
            if not lane.done.is_set():r['sync2']=lane.samples(18)
def render(seed):
    import cerebras_edit
    f.guard(f.ui_agent.provider.API=='api.cerebras.ai' and 'LiveOS Personal API' in cerebras_edit.VAULT,'WRONG_PROVIDER')
    v=json.loads((seed/'intent.json').read_text())
    req,spec,ctx=v['request'],v['trigger'],v['context']
    key=cerebras_edit.connect()
    r.update(context=ctx,request=req)
    print('start',req,flush=True)
    try:
        with f.compiler(base/'prefix.js') as build,touches(),ExitStack() as stack:
            fast_lane.FastLane.arm()
            f.launch()
            f.guard(f.from_ledger()==ctx,'STALE_SCREEN')
            current=lambda:f.from_ledger()==ctx
            lane=stack.enter_context(closing(fast_lane.FastLane(current,r['events'])))
            stack.callback(f.stop)
            grp=stack.enter_context(closing(stream.ToolGroup([(req,spec)],ctx,build,key,out,r,current,lane=lane)))
            f.guard(grp.mode=='on_demand','WRONG_MODE')
            interact(lane,grp,ctx)
    finally:
        if pipe is not None:
            pipe.stdin.close()
            pipe.wait(timeout=4)
        save()
        print('events',[(v['type'],v.get('revision'),v.get('reason','')) for v in r['events'] if v['type'] in ('received','selection','touch','error')][-26:])
    assert r['completed']

def benchmark(name,seed=None):
    global out,r,base,pipe
    import aa_demo
    f.guard(re.fullmatch('[a-z0-9-]+',name) and (not seed or re.fullmatch('[a-z0-9-]+',seed)),'BAD_NAME')
    base=Path('float-qa/one-tool').resolve()
    out=base/name
    out.mkdir(mode=0o700)
    pipe=None
    r=dict(completed=False,events=[],actions=[])
    f.target()
    f.guard(not f.read('armed',raw=True),'OTHER_TOOL_ACTIVE')
    f.guard(not f.adc('shell','pidof org.haipro.liveos.skyqa || true').strip(),'OTHER_VOICE_SESSION')
    f.guard(b'mode=on_demand' in f.adc('shell','content query --uri content://org.haipro.liveos.floatqa.settings/generation'),'SELECT_ON_DEMAND')
    previous=f.EVENT
    f.EVENT=aa_demo.CHAT_PACKAGE
    try:
        with liveui._lock():
            f.adc('shell','am','force-stop','--user','0',f.HOST)
            aa_demo.check_artifact(f.EVENT,aa_demo.HERE/'chat-source/build/chat-source.apk')
            aa_demo.check_artifact(f.HOST,base.parent/'note-fix/floatqa.apk')
            try:
                if seed is None:ask()
                render(base/seed if seed else out)
            finally:
                stop()
                f.adc('shell','am','force-stop','--user','0',f.HOST)
                f.adc('shell','am','force-stop','--user','0',f.EVENT)
                save()
    finally:
        f.EVENT=previous


if __name__=='__main__':
    os.umask(0o077)
    ap=argparse.ArgumentParser()
    ap.add_argument('name')
    ap.add_argument('--seed',help='Earlier verified intent under float-qa/one-tool. Skip the voice step.')
    args=ap.parse_args()
    benchmark(args.name,args.seed)
