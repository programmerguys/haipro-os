"""Cold lesson content, warmed Codex transport. Only the model supplies the MDX."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack,closing
from pathlib import Path
from time import monotonic_ns as ns,sleep,monotonic
import argparse,json,os,subprocess,sys,threading
import aa_one as capture
from codex_live_loop import LiveCodex
from lesson_turns import PACKAGE,TITLE,TEXT,TRIGGER,slider
import fast_lane,float_runtime as f,liveui,tool_stream
from turn_timeline import clock
import short_lesson
from card_cases import CASES,action_request

HERE=Path(__file__).resolve().parent

def plot(e):
    return next((x for x in e['tree']['items'] if x['type']=='plot' and x['label'] and x['w']>0 and x['h']>0),None)

def usable(e,output=plot):
    return e['type']=='tree' and e.get('slot')==0 and e['revision']>0 and slider(e) and output(e)

def await_release(lane):
    """Don't detach an active slider when the next lesson changes its parent."""
    pos=len(lane.events)
    last=next((e for e in reversed(lane.events[:pos]) if e['type']=='touch' and e['slot']==0),None)
    if last and last.get('down') and not last.get('up'):
        return lane.wait(lambda e:e['type']=='touch' and e['slot']==0 and e.get('up')
            and e['down']['ns']==last['down']['ns'],pos,timeout=8)['up']['ns']
    return None

def run(out,prefix,request,guide,model,tier,*,provider,flash_port,flash_key,direct=False,lesson="curve",followups=0,manual=False,regions=False,action_views=False):
    f.guard(f.ADB[-1]=='emulator-5588','WRONG_DEVICE')
    f.target()
    f.EVENT=PACKAGE
    f.guard(not f.adc('shell','pidof org.haipro.liveos.skyqa || true').strip(),'SKY_NOT_OFF')
    case=CASES.get(lesson)
    short=lesson=='short'
    output=short_lesson.amount if short else plot
    def ready(e):return bool(usable(e,output) and (not short or short_lesson.candles(e)))
    title,text=(short_lesson.TITLE,short_lesson.TEXT) if short else (TITLE,TEXT)
    if case:title,text=case.title,case.text
    note=dict(label=title,hidden=False,rows=[dict(title=text)])
    events=[]
    shots=[]
    rpt=dict(lesson=lesson,events=events,request=request,attempts=[],stages=shots,actions=[],guide_sha=f.digest(guide.encode()),prepared_ns=ns())
    rpt["action_views"]=action_views
    capture.out=out
    (out/'guide.md').write_text(guide)
    def save():
        p=out/'pending.json'
        p.write_text(json.dumps(rpt,ensure_ascii=False,indent=2))
        p.replace(out/'log.json')
    def snap(label):
        f.focus()
        (out/(label+'.png')).write_bytes(f.adc('exec-out','screencap','-p'))
    try:
        with ExitStack() as stack:
            stack.enter_context(liveui._lock())
            worker=stack.enter_context(ThreadPoolExecutor(2))
            rpt['transport']='official-warm' if direct else provider
            deltas=None
            if regions:
                from delta_lesson import DeltaStream
                deltas=DeltaStream()
                rpt['incremental']=True
            if direct:
                from flash_direct import warm_flash
                rpt['responses']=[]
                flash_port,flash_key=stack.enter_context(warm_flash(flash_key,rpt['responses'],on_delta=deltas))
            prep=worker.submit(LiveCodex,guide,rpt,model=model,tier=tier,provider=provider,flash_port=flash_port,flash_key=flash_key,regions=regions)
            try:build=stack.enter_context(f.compiler(prefix,turns=True))
            finally:client=stack.enter_context(closing(prep.result()))
            stack.enter_context(capture.touches())
            f.adc('shell','-T',f"run-as {PACKAGE} sh -c 'mkdir -p files && cat > files/note.json'",data=json.dumps(note,ensure_ascii=False).encode())
            fast_lane.FastLane.arm()
            f.launch()
            stack.callback(f.stop)
            f.guard(f.from_ledger()==note,'LESSON_CHANGED')
            lane=stack.enter_context(closing(fast_lane.FastLane(lambda:f.from_ledger()==note,events)))
            f.write('trigger',json.dumps({'widgets':[TRIGGER]},ensure_ascii=False))
            rect=tool_stream.wait_file('buttons.json')[0]
            labels=json.dumps([TRIGGER['label']]).encode()
            mode=b'true' if action_views else b'false'
            f.publish(build.header+b'\n;globalThis.__liveFloatStart('+labels+b',-1,null,false,true,'+mode+b');\n')
            lane.wait(lambda e:e['type']=='tree' and e['revision']==0,timeout=9)
            rpt['sync1']=lane.samples(15)
            snap('start')
            if followups:
                from live_followups import exercise
                exercise(lane,client,build,request,rpt,rect,out,worker,followups,manual,snap,save,deltas=deltas,case=case)
                return
            publishing=threading.Event()
            def latest():
                return next(e for e in reversed(events) if ready(e))
            def apply(arg,arrived):
                f.guard(lane.valid() and not any(e['type']=='selection' and e['index']!=0 for e in events),'CLOSED')
                n=len(rpt['attempts'])+1
                doc=arg.get('source','')
                final=arg.get('final') is True
                f.guard(f.ui_agent.source_ok(doc),'INVALID_SOURCE')
                record=dict(received_ns=arrived,sha=f.digest(doc.encode()),final=final,attempt=n)
                rpt['attempts'].append(record)
                (out/f'call-{n}.mdx').write_text(doc)
                problem=''
                if final and not shots:problem='Publish a minimal interactive draft with final=false first.'
                if '<Scrub' not in doc:problem='Include an actual Scrub bound to the state.'
                if short and '<Candles' not in doc:problem='Use Candles with historical data and current price.'
                if short and '盈亏' not in doc:problem='Keep the signed live 盈亏 amount visible.'
                if not short and '<Plot' not in doc:problem='Use Plot to draw the live function.'
                if shots and doc.splitlines()[0]!=shots[0]['hook']:
                    problem='Keep this exact first line to preserve the active state: '+shots[0]['hook']
                if shots and doc.strip()==(out/f"stage-{len(shots)}.mdx").read_text().strip():
                    problem='Provide a visible improvement before completing the lesson.'
                if short and not problem:problem=short_lesson.literal_math_issue(doc)
                if not problem:
                    mod,_,problem=build(dict(stream='final',source=doc,state={}))
                record['checked_ns']=ns()
                record['issue']=problem
                print('tool',n,'final',final,'check',problem[:155] or 'ok',flush=True)
                if problem:
                    hint='Correct only this issue; retry publish with full MDX.'
                    if 'TS2339' in problem:
                        hint='Only use fields actually returned from usePage. Pass the Scrub label as a literal Chinese string. Retry full MDX.'
                    if 'MDX_EMPTY' in problem or 'MDX_PARSE' in problem:
                        hint=('Keep the first hook line, then a blank line and <View> immediately. '
                              'No other declarations. Inline all expressions in JSX via ui fields. '
                              'Put comparisons inside JSX braces. Retry publish with full MDX.')
                    return dict(ok=False,error=problem[:380],instruction=hint)
                rev=len(shots)+1
                code=tool_stream.mount(mod,0,not final,turn=1)
                if shots and short:
                    publishing.set()
                    record['release_ns']=await_release(lane)
                pos=len(events)
                start=ns()
                sha,tree,frame=lane.push(code,rev)
                ev=lane.wait(lambda e:ready(e) and e['revision']==rev and e['sha256']==sha,pos,timeout=5)
                f.guard(ev['tree']['complete']==final,'UNEXPECTED_RECEIPT')
                st=dict(revision=rev,attempt=n,sent_ns=start,ack_ns=ns(),device_ns=ev['ns'],batch=ev['batch'],
                        final=final,hook=doc.splitlines()[0],sha=sha,output=output(ev),slider=slider(ev)[3])
                if short:st['candles']=short_lesson.candles(ev)
                else:st['plot']=st['output']
                shots.append(st)
                publishing.clear()
                (out/f'stage-{rev}.mdx').write_text(doc)
                print('MOUNT',rev,round((ev['ns']-rpt['tap_ns'])/1e6),st['slider'].get('value'),st['output'].get('value',st['output']['label']),flush=True)
                return dict(ok=True,finished=final,revision=rev,screen='Android draw committed, slider enabled',
                     measured=dict(slider=st['slider'],**{('pnl' if short else 'plot'):st['output']}),instruction='Finish now.' if final else 'The user is dragging. Finalize now without moving the slider or resetting its value.')
            def compute():
                try:
                    tap=lane.wait(lambda e:e['type']=='selection' and e['index']==0,timeout=7)
                    rpt['tap_ns']=tap['ns']
                    client.run(request,apply,lambda:lane.model_started(0,1))
                except Exception as exc:
                    print('SERVER ERROR',str(exc)[:180],flush=True)
                    raise
            # A persistent shell keeps process setup out of the measured gesture.
            shell=stack.enter_context(subprocess.Popen([*f.ADB,'shell','-T','sh'],
                stdin=subprocess.PIPE,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL))
            stack.callback(shell.stdin.close)
            def drag(i,target,duration):
                f.guard(lane.valid(),'CLOSED')
                ev=latest()
                left,y,w,item=slider(ev)
                start=(item.get('value') or {}).get('now',50)/100.
                if short:
                    pad=ev['frame']['density']*11
                    left+=pad
                    w-=2*pad
                x1,x2=round(left+w*start),round(left+w*target)
                y=round(y)
                action=dict(seq=i,start_ns=ns(),event_start=len(events),start_x=x1,end_x=x2,y=y,revision=ev['revision'])
                rpt['actions'].append(action)
                shell.stdin.write(f'cmd input touchscreen swipe {x1} {y} {x2} {y} {duration}\n'.encode())
                shell.stdin.flush()
                up=lane.wait(lambda e:e['type']=='touch' and e.get('up') and e.get('slot')==0,action['event_start'],4)
                action.update(up=up['up']['ns'],down=up['down']['ns'])
                print('DRAG',i,'rev',ev['revision'],'to',latest()['revision'],'start',round((up['down']['ns']-rpt['tap_ns'])/1e6),
                      'value',output(latest()).get('value',output(latest())['label']),flush=True)
            with capture.film('sample'):
                future=worker.submit(compute)
                try:
                    sleep(1.45)
                    x=round(rect['x']+rect['w']/2);y=round(rect['y']+rect['h']/2)
                    f.focus()
                    f.adc('shell',f'input touchscreen swipe {x} {y} {x} {y} 72')
                    until=monotonic()+62
                    while not any(ready(e) for e in reversed(events[-15:])):
                        if future.done():future.result()
                        f.guard(lane.valid() and monotonic()<until,'NO_INTERACTIVE_PLOT')
                        sleep(.003)
                    i=0
                    while not (shots and shots[-1]['final']):
                        if publishing.is_set():
                            if future.done():future.result()
                            sleep(.01)
                            continue
                        i+=1
                        drag(i,((.20,.80,.15,.85) if short else (.095,.91,.25,.75))[(i-1)%4],940 if i==1 else 1460)
                        if future.done():future.result()
                        sleep(.09)
                    sleep(.30)
                    for target in ((.25,.50,.75) if short else (.50,.14,.84)):
                        i+=1
                        drag(i,target,750)
                        sleep(.56)
                    future.result(timeout=9)
                    sleep(.5)
                    snap('final')
                    sleep(.8)
                    rpt['completed']=True
                except Exception as err:
                    rpt['failure']=str(err)[:240]
                    print('FAIL',rpt['failure'],flush=True)
                    snap('problem')
                    snap('final')
            rpt['sync2']=lane.samples(15)
            rpt['clock']=clock(rpt)
            f.guard(rpt.get('completed'),rpt.get('failure','INCOMPLETE'))
    finally:save()

if __name__=='__main__':
    a=argparse.ArgumentParser()
    a.add_argument('out',type=Path)
    a.add_argument('--prefix',required=True,type=Path)
    a.add_argument('--lesson',choices=['curve','short',*CASES],default='curve')
    a.add_argument('--request')
    a.add_argument('--guide',type=Path)
    a.add_argument('--model')
    a.add_argument('--tier',choices=['default','priority','ultrafast'])
    a.add_argument('--provider',choices=['openai','deepseek'],default='deepseek')
    route=a.add_mutually_exclusive_group()
    route.add_argument('--flash-port',type=int,default=13445)
    route.add_argument('--flash-direct',action='store_true',help='Preconnect official DeepSeek HTTPS with a provider credential on stdin')
    a.add_argument('--followups',type=int,choices=range(0,9),default=0,
                   help='Respond to this many additional real taps in the same teaching session')
    a.add_argument('--incremental',action='store_true',help='Only emit changed MDX regions through the direct model stream')
    a.add_argument('--action-views',action='store_true',help='Tap to generate new visual tools. Hold the same input across the transition.')
    a.add_argument('--manual',action='store_true')
    args=a.parse_args()
    if args.followups and args.lesson=='curve':a.error('Use a card lesson with --followups')
    if args.action_views:
        if args.lesson not in CASES or not args.incremental:a.error('Action views need an incremental card lesson.')
        if not args.guide:args.guide=HERE/'float-js/action-views.md'
        if not args.request:args.request=action_request(CASES[args.lesson])
    if args.lesson in CASES:
        if not args.incremental:a.error('Card cases require --incremental')
        if not args.guide:args.guide=HERE/'float-js/card-delta.md'
        if not args.request:args.request=CASES[args.lesson].request
    if args.manual and not args.followups:a.error('Manual exercise requires --followups')
    if args.incremental:
        if not args.followups or not args.flash_direct:a.error('Region streaming requires --followups and --flash-direct')
        if not args.guide:args.guide=HERE/'float-js/short-delta.md'
    if args.followups and not args.guide:args.guide=HERE/'float-js/short-followups.md'
    if args.flash_direct and args.provider!='deepseek':a.error('--flash-direct requires DeepSeek')
    if not args.request:
        args.request=short_lesson.REQUEST if args.lesson=='short' else (
            '我想拖动系数 a，直观看到 y = ax² 怎么变。a 从 -2 到 2，步长 0.1，初始为 1。'
            '标出 x = 1 时曲线上的点和 y 的值。让我能分清正、负和零三种情况。')
    args.guide=args.guide or HERE/'float-js'/('short-lesson.md' if args.lesson=='short' else 'loop.md')
    key=None
    if args.provider=='deepseek':
        if sys.stdin.isatty():a.error('Pipe the credential for the selected DeepSeek transport on stdin')
        key=sys.stdin.readline(4096).strip()
        if not key:a.error('Missing loopback credential')
    os.umask(0o077)
    args.out.mkdir(mode=0o700)
    run(args.out,args.prefix,args.request,args.guide.read_text(),args.model,args.tier,provider=args.provider,flash_port=args.flash_port,flash_key=key,direct=args.flash_direct,lesson=args.lesson,followups=args.followups,manual=args.manual,regions=args.incremental,action_views=args.action_views)
