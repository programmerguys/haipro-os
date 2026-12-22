"""Synthetic bill, real Skydive WebRTC and real device touch. Run on the isolated QA AVD only."""
from contextlib import ExitStack,closing,contextmanager
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from time import monotonic_ns as ns, sleep, strftime
import argparse
import json
import os
import re
import select
import subprocess as sp
import threading

import active_account
import bridge
import early
import float_runtime as f
import frametime as ft
import liveui
import measure
import ui_agent
import skydive_float
from tool_stream import ToolGroup

HERE=Path(__file__).resolve().parent
SAY='今天这三笔，三个人平摊。生成一个悬浮面板，能取消任意一笔，能加减人数。显示总额和大号的人均金额。'


CHAT_SAY='帮我们算群里的账，晚饭旁边调人数试算，车费旁边选乘客。奶茶旁边按聊天原文合并三笔，抵掉垫付，列出谁转谁多少，可以勾选已还。做这三个独立按钮。'
CHAT_PACKAGE='org.haipro.liveos.groupqa'

MULTI_SAY='在今天这三笔账单旁边，分别放三个悬浮按钮。早餐旁边做个两人平摊，人数能调。打车旁边放个报销勾选。晚餐旁边做个折扣计算器，先按九折，可以加减折扣。'


def log(*args):
    print(strftime('%T'),*args,flush=True)


def check_artifact(name,apk):
    path=f.adc('shell','pm path '+name).decode().strip()
    f.guard(re.fullmatch(r'package:/data/app/[A-Za-z0-9_=/~+.-]+/base\.apk',path),'INVALID_BASE')
    f.guard(f.adc('shell','sha256sum '+path[8:]).decode().split()[0]==f.digest(apk.read_bytes()),'APK_MISMATCH')


def snap(folder,name):
    return ft._capture(folder/(name+'.png'))


@contextmanager
def recording(folder,size):
    f.target()
    f.focus()
    cap=ft.FrameProbe(folder,max_seconds=110)
    cap.before=snap(folder,'before')
    cap.sync1=ft._sync(5)
    cmd=(f'echo $$ >&2; exec screenrecord --output-format=h264 --bugreport --size {size} '
         '--bit-rate 12M --time-limit 110 -')
    cap.recorder=sp.Popen([*f.ADB,'shell','-T',cmd],stdin=sp.DEVNULL,stdout=sp.PIPE,stderr=sp.PIPE)
    try:
        if select.select([cap.recorder.stderr],[],[],4)[0]:
            line=cap.recorder.stderr.readline().strip()
            if line.isdigit():cap.pid=int(line)
        f.guard(cap.pid,'RECORD_NO_PID')
        cap.reader=threading.Thread(target=cap._read,daemon=True)
        cap.reader.start()
        f.guard(cap.ready.wait(6) and cap.recorder.poll() is None,'RECORD_NOT_READY')
        cap.mark()
        yield
    finally:
        stop=ns()
        ended=cap.recorder.poll() is not None
        cap.close()
        post=ft._sync(5)
        measure._save(folder/'frametime-capture.json',dict(chunks=cap.chunks,pre=cap.sync1,
            post=post,stop_ns=stop,note=cap.note,elapsed_limit=ended,size=size))


def tap(x,y):
    start=ns()
    # A short stationary touch is visible when the emulator's touch indicator is enabled.
    f.adc('shell',f'input touchscreen swipe {x} {y} {x} {y} 104')
    return dict(start_ns=start,end_ns=ns(),x=x,y=y)


def point(frame,tree,pattern):
    items=tree['items']
    for kind in ('button','text'):
        for i in items:
            if i['type']==kind and not i.get('disabled') and re.search(pattern,i['label'],re.I):
                x=round(frame['x']+(i['x']+i['w']/2)*frame['density'])
                y=round(frame['y']+(i['y']+i['h']/2)*frame['density'])
                f.guard(frame['x']<x<frame['x']+frame['w'] and frame['y']<y<frame['y']+frame['h'],'OUTSIDE_WIDGET')
                return x,y
    raise RuntimeError('MISSING_TOUCH_TARGET')


def interact(folder,r):
    frame=f.read('frame.json')
    f.guard(frame['sha256']==r['bundle_sha'],'WRONG_WIDGET')
    r['frame']=frame
    first=f.tree()
    r['initial']=first
    before=snap(folder,'tap-before')
    coord=point(frame,first,'打车|出行|车费|出租|交通|26[.元]|taxi')
    touch=tap(*coord)
    touch['before']=before
    r['first_tap']=touch
    receipt=f.read('touch.json')
    f.guard(receipt and 'up' in receipt,'NO_NATIVE_TOUCH')
    touch['receipt']=receipt
    touch['ms']=receipt['down']['ms']
    sleep(.38)
    touch['after']=snap(folder,'tap-after')
    r['after_first']=f.tree()
    log('FIRST_TOUCH',coord,receipt['down']['ms'])
    f.guard(r['after_first'].get('event'),'NO_PRESS_EVENT')
    r['operations']=[]
    def op(tag,pattern):
        sleep(.81)
        current=f.tree()
        xy=point(f.read('frame.json'),current,pattern)
        record=tap(*xy)
        sleep(.45)
        record.update(tag=tag,tree=f.tree(),snapshot=snap(folder,tag))
        r['operations'].append(record)
        log('ACTION',tag,*xy)
    op('less',r'减少|减一|减人|减员|人数减|少一|decrease|minus|^[−–-]$')
    op('more',r'增加|加一|加人|加员|人数加|多一|上调|增员|加分摊|increase|plus|^[+＋]$')
    if 'early_touch' not in r:
        op('four',r'增加|加一|加人|加员|人数加|多一|上调|增员|加分摊|increase|plus|^[+＋]$')
    op('include',r'打车|出行|车费|出租|交通|26[.元]|taxi')
    sleep(.80)
    f.focus()
    # Exercise the underlying app directly, outside the overlay rectangle.
    start=ns()
    f.adc('shell','input touchscreen swipe 487 946 487 460 640')
    sleep(.64)
    f.focus()
    r['outside']=dict(start_ns=start,after=snap(folder,'scrolled'),
        ledger=json.loads(f.adc('exec-out','run-as',f.EVENT,'cat','files/visible.json')),
        frame=f.read('frame.json'),tree=f.tree())
    f.guard(r['outside']['frame']['sha256']==frame['sha256'] and
            r['outside']['tree']['event']==r['operations'][-1]['tree']['event'],'TOUCH_INTERCEPTED')
    sleep(.78)
    last=tap(*point(frame,f.tree(),'关闭浮层'))
    sleep(.82)
    f.focus()
    r['dismiss']=dict(tap=last,closed=f.read('closed',raw=True),after=snap(folder,'dismissed'))
    f.guard(not f.read('armed',raw=True) and not f.read('visible',raw=True),'FAILED_TO_DISMISS')
    sleep(.56)


def bill_tools(buttons,requests,chat=False):
    """Recognize the three QA actions independently of placement and command order."""
    patterns=(r'平摊|分摊|均摊|均分|AA|人均|早餐|早饭|split',
              r'报销|打车|车费|reimburs',
              r'折扣|打折|折价|折后|晚餐|晚饭|discount')
    if chat:
        patterns=(r'晚饭|晚餐|餐费|试算|人均|饭钱|餐饮|平摊|均分|分摊|均摊|调整人数',
                  r'乘客|乘车|选人|打车|车费|搭车|上车|坐车',
                  r'结算|结清|总账|总计|合并|汇总|转账|奶茶|抵扣|收款|清账|结账|总览')
    f.guard(len(buttons)==len(requests)==len(patterns),'EXPECTED_THREE')
    # A settlement request may mention every item. Match the most specific
    # complete assignment rather than moving labels or assuming row order.
    from itertools import permutations
    def score(which,i):
        pattern=patterns[which]
        return (4*bool(re.search(pattern,buttons[i]['label'],re.I))
                +bool(re.search(pattern,requests[i][0],re.I)))
    ranked=sorted((sum(score(k,i) for k,i in enumerate(order)),order)
                  for order in permutations(range(len(patterns))))
    points,order=ranked[-1]
    f.guard(points>ranked[-2][0] and all(score(k,i) for k,i in enumerate(order)),'AMBIGUOUS_TOOL')
    return list(order)


def business_point(frame,tree,pattern):
    targets=[v for v in tree['items'] if v.get('type')=='button' and
             v.get('label') not in ('收起浮层','关闭浮层') and not v.get('disabled')]
    named=[v for v in targets if re.search(pattern,v['label'],re.I)]
    if named or len(targets)==1:
        return point(frame,{'items':named or targets},'.*')
    return point(frame,tree,pattern)


def multi_test(folder,r,session,chat=False):
    """Exercise the actual rendered targets. No case-specific code goes to the writer."""
    def state(i):
        deadline=ns()+4_000_000_000
        while ns()<deadline:
            v=f.read('tree.json')
            if v and v.get('slot')==i and any(k.get('type')=='button' and k.get('label')!='收起浮层' for k in v.get('items',[])):
                return v
            sleep(.05)
        raise RuntimeError('MISSING_SLOT')

    def show(i,tag):
        sleep(.9)
        controls=f.read('buttons.json')
        b=controls[i]
        tap(round(b['x']+b['w']/2),round(b['y']+b['h']/2))
        f.guard(session.activate(timeout=5)==i,'WRONG_TAP')
        sleep(.44)
        tree=state(i)
        log('TOOL',i,b['label'])
        r['operations'].append(dict(tag=tag,snapshot=snap(folder,tag),tree=tree,selection=f.read('selection.json')))
        return tree

    def change(i,pattern,tag):
        sleep(.7)
        tree=state(i)
        xy=business_point(f.read('frame.json'),tree,pattern)
        record=tap(*xy)
        sleep(.50)
        record.update(tag=tag,snapshot=snap(folder,tag),tree=state(i),receipt=f.read('touch.json'))
        r['operations'].append(record)
        log('TOUCH',tag,xy)

    r['operations']=[]
    order=bill_tools(r['buttons'],session.requests,chat)
    r['qa_order']=order
    f.guard(len(order)==3 and order[0]==r['open']['index'],'EXPECTED_THREE')
    a,b,c=order
    r['initial']=state(a)
    sleep(.48)
    before=snap(folder,'tap-before')
    more=r'增加|加一|加人|加员|人数加|多一|上调|增员|加分摊|increase|plus|^[+＋]$'
    less=r'减少|减一|减人|人数减|减员|下调|少一|minus|decrease|[−–-]'
    # When the actual party is at the configured maximum, try one fewer,
    # then press the inverse, never pressing a disabled or unrelated action.
    trial,restore=(less,more) if chat else (more,less)
    xy=point(f.read('frame.json'),r['initial'],trial)
    hit=tap(*xy)
    hit.update(before=before,receipt=f.read('touch.json'))
    hit['ms']=hit['receipt']['down']['ms']
    r['first_tap']=hit
    sleep(.50)
    hit['after']=snap(folder,'tap-after')
    r['after_first']=state(a)
    if chat:
        change(a,restore,'restored-meal')
        show(b,'second')
        show(c,'third')
        f.guard('model_closed_ns' in r,'CHANNEL_NOT_CLOSED')
        show(a,'edit-meal')
        change(a,less,'changed-meal')
        show(c,'independent-meal')
        show(b,'edit-ride')
        change(b,r'小夏','marked')
        show(c,'independent-ride')
        change(c,r'勾选|标记|结清|已付|已转|已还|清账|转账|结算|小林|小夏|阿哲|切换|完成','adjusted')
        show(b,'still-marked')
        show(c,'settled')
    else:
        show(b,'second')
        change(b,r'报销|勾选|提交|标记|切换|确认','marked')
        show(c,'third')
        change(c,r'减|调低|下调|降低|便宜|减少|降折|minus|decre|[−–-]','adjusted')
        show(b,'still-marked')
    show(a,'returned')
    sleep(.83)
    tap(*point(f.read('frame.json'),state(a),'收起浮层'))
    sleep(.55)
    r['collapse']=f.read('selection.json')
    snap(folder,'collapsed')
    layer=skydive_float.wait_file('layer.json')
    if layer.get('expanded'):
        tap(layer['x'],layer['y'])
        sleep(.55)
        r['folded']=f.read('layer.json')
        snap(folder,'folded')
    sleep(.62)
    f.stop()
    f.focus()
    r['dismiss']=dict(closed=f.read('closed',raw=True),after=snap(folder,'dismissed'))
    sleep(.55)


def run(folder,qa,options,report):
    # Import order matters: this credential helper lives outside the experimental worktree.
    identity=active_account.email()
    f.guard(identity=='hi@cyberpoetai.com' and 'liveos-warm-voice' in ui_agent.provider.__file__,'PERSONAL_ONLY')
    import cerebras_edit
    key=cerebras_edit.connect()
    if options.pcm:
        clip=options.pcm.read_bytes()
    else:
        import hybrid_audio
        report['spoken']=CHAT_SAY if options.chat else (MULTI_SAY if options.multi else SAY)
        clip=hybrid_audio.pcm(report['spoken'])
    (folder/'speech.pcm').write_bytes(clip)
    report.update(pcm_sha256=f.digest(clip),attempt='fresh')
    f.target()
    check_artifact(f.EVENT,HERE/('chat-source/build/chat-source.apk' if options.chat else 'bill-source/build/bill-source.apk'))
    check_artifact(f.HOST,qa/'note-fix/floatqa.apk')
    with ExitStack() as stack:
        build=stack.enter_context(f.compiler(qa/'prefix.js'))
        connection=stack.enter_context(ExitStack())
        sky=connection.enter_context(bridge.companion())
        f.guard(sky.single('matches',identity=identity)['matches'],'ACCOUNT_MISMATCH')
        stack.callback(f.adc,'shell','input keyevent KEYCODE_HOME')
        f.launch()
        stack.callback(f.stop)
        show=f.adc('shell','settings get system show_touches').decode().strip()
        f.guard(show in ('0','1','null'),'UNEXPECTED_TOUCH_SETTING')
        if show!='1':
            stack.callback(f.adc,'shell','settings delete system show_touches' if show=='null' else 'settings put system show_touches '+show)
            f.adc('shell','settings put system show_touches 1')
        context=f.from_ledger()
        report['context']=context
        png=f.adc('exec-out','screencap','-p')
        f.focus()
        voice=early.Voice(True)
        stack.callback(voice.release)
        send=sky.run(clip,early=True,target_check=f.focus,overlay=True,multi=options.multi)
        stack.callback(send.close)
        tls=None if options.multi else stack.enter_context(closing(ui_agent.provider.SpeechConnection()))
        pool=stack.enter_context(ThreadPoolExecutor(2))
        def emit(event):
            kind=event.get('type')
            voice.emit(event)
            if kind in ('READY','SPEECH_START','SPEECH_END','PANEL','DONE'):
                log(kind)
            if kind=='SPEECH_END':
                pool.submit(f.write,'mic','thinking')
        send.prepare(png,emit)
        with recording(folder,options.size):
            try:
                f.write('mic','listening')
                sleep(.48)
                send(png,emit)
                # DONE is emitted only after the Android worker has released
                # its WebRTC peer. Close the companion and its forward now.
                connection.close()
                report['sky_closed_ns']=ns()
                f.adc('shell','am','force-stop','--user','0',bridge.PACKAGE)
                report['stopped_before_render']=not f.adc('shell','pidof '+bridge.PACKAGE+' || true').strip()
                f.guard(report['stopped_before_render'],'SKYDIVE_STILL_RUNNING')
                report['events']=voice.snapshot()
                f.guard(any(x.get('energy') and x.get('delta',0)>0 for x in report['events'] if x['type']=='RTC_AUDIO_END'),'NO_RTC_AUDIO')
                log('intent',voice.take(timeout=0)[:220])
                def unchanged():
                    return f.from_ledger()==context
                if options.multi:
                    def select_tool(buttons):
                        log('ANCHORS',[(b['label'],b['x'],b['y']) for b in buttons])
                        button=buttons[bill_tools(buttons,session.requests,options.chat)[0]]
                        snap(folder,'button')
                        sleep(.35)
                        report['trigger_tap']=tap(round(button['x']+button['w']/2),round(button['y']+button['h']/2))
                    session=ToolGroup.from_voice(voice,context,build,key,folder,report,unchanged)
                    stack.callback(session.close)
                    select_tool(report['buttons'])
                    f.guard(session.activate(timeout=6) is not None,'NO_CLICK')
                else:
                    def hit(button):
                        log('BUTTON',button)
                        snap(folder,'button')
                        sleep(.35)
                        x,y=(round(button[k]+button[d]/2) for k,d in [('x','w'),('y','h')])
                        report['trigger_tap']=tap(x,y)
                    def themed(doc):
                        chunk,source,issue=build(doc)
                        if not issue:
                            f.guard(chunk.endswith(b'});\n'),'MISSING_HOST_BINDING')
                            name=json.dumps(report['trigger']['label']).encode('ascii')
                            chunk=chunk[:-4]+b'},'+name+b');\n'
                        return chunk,source,issue

                    def touch_early(frame,tree):
                        xy=point(frame,tree,r'增加|加一|加人|加员|人数加|多一|上调|增员|加分摊|increase|plus|^[+＋]$')
                        mark=tap(*xy)
                        mark['receipt']=f.read('touch.json')
                        report['early_touch']=mark
                        log('EARLY_TOUCH',xy)
                        def read_response():
                            sleep(.12)
                            return snap(folder,'early-after')
                        pool.submit(read_response)
                    skydive_float.present(voice,context,themed,key,tls,folder,report,current=unchanged,
                                           click=hit,on_part=touch_early if options.touch_early else None)
                log('VISIBLE')
                if options.multi:
                    multi_test(folder,report,session,options.chat)
                else:
                    interact(folder,report)
                report['completed']=True
            finally:
                report['events']=voice.snapshot()
                measure._save(folder/'report.json',report)


def main():
    os.umask(0o077)
    a=argparse.ArgumentParser()
    a.add_argument('name')
    a.add_argument('--pcm',type=Path)
    a.add_argument('--multi',action='store_true')
    a.add_argument('--chat',action='store_true',help='Use the isolated group expense chat fixture')
    a.add_argument('--touch-early',action='store_true')
    a.add_argument('--size',choices=['1080x2424','720x1616','540x1212'],default='1080x2424')
    opts=a.parse_args()
    if opts.chat and not opts.multi:
        from aa_one import benchmark
        f.guard(not opts.pcm and not opts.touch_early,'USE_SINGLE_BENCHMARK')
        return benchmark(opts.name)
    if opts.chat:
        f.EVENT=CHAT_PACKAGE
    f.guard(re.fullmatch('[a-z0-9-]+',opts.name),'BAD_NAME')
    qa=Path('float-qa').resolve()
    folder=qa/opts.name
    folder.mkdir(mode=0o700)
    report={'completed':False}
    f.target()
    with liveui._lock():
        try:
            run(folder,qa,opts,report)
        finally:
            measure._save(folder/'report.json',report)
            f.adc('shell','am','force-stop','--user','0',bridge.PACKAGE)
            report['sky_stopped']=not f.adc('shell','pidof '+bridge.PACKAGE+' || true').strip()
            measure._save(folder/'report.json',report)
            f.guard(report['sky_stopped'],'SKYDIVE_NOT_STOPPED')


if __name__=='__main__':
    main()
