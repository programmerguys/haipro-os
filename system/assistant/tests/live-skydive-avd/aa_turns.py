"""Run an isolated continuous generation session on the synthetic chat only."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing,ExitStack
import json,os,sys,re
from pathlib import Path
from time import monotonic_ns as ns, sleep
import aa_demo,aa_one as capture,fast_lane,liveui,float_runtime as f
from generative_turns import TurnSession,buttons

GOAL='聚会 AA，帮我把这几笔开销做成可以点进去看的账单。我要看清每笔钱是怎么算的。'
TRIGGER=dict(label='算账',x=.22,y=.82,shape='pill',bg='#171717',fg='#FFFFFF')

def choose(items,seen,subjects=()):
    # Test driver only. Prefer an unvisited forward action in reading order.
    # No business routes or button names are supplied to the generator.
    forward=[i for i in items if not re.search('^(返回|上一步|关闭|取消|完成|退出|收起|发送|支付|转账|复制到)',i['label'])]
    relevant=[i for i in forward if any(name in i['label'] for name in subjects)]
    forward=relevant or forward
    options=[i for i in forward if i['label'] not in seen] or forward or items
    return min(options,key=lambda i:(i['y'],i['x']))

def test(out,prefix,key,count,manual,request=GOAL,*,provider=None):
    if provider is None:provider=f.ui_agent.provider
    assert f.ADB[-1]=='emulator-5588'
    f.target()
    f.EVENT=aa_demo.CHAT_PACKAGE
    f.guard(not f.adc('shell','pidof org.haipro.liveos.skyqa || true').strip(),'SKY_NOT_OFF')
    report=dict(events=[],actions=[],snapshots=[],anchors=[],tap_policy='manual' if manual else 'mentioned subject, visible forward, unvisited first')
    events=report['events']
    capture.out=out
    def save():
        t=out/'temp.json'
        t.write_text(json.dumps(report,ensure_ascii=False,indent=2))
        t.replace(out/'log.json')
    def click(x,y,label):
        f.focus()
        print('INPUT',label,round(x),round(y),flush=True)
        report['actions'].append(dict(label=label,x=round(x),y=round(y),host_ns=ns()))
        f.adc('shell',f'input touchscreen swipe {round(x)} {round(y)} {round(x)} {round(y)} 86')
    def snap(name):
        f.focus()
        report['anchors'].append(f.read('buttons.json')[0])
        report['snapshots'].append(dict(name=name,host_ns=ns(),event_limit=len(events)))
        (out/(name+'.png')).write_bytes(f.adc('exec-out','screencap','-p'))
    try:
        with ExitStack() as stack:
            stack.enter_context(liveui._lock())
            build=stack.enter_context(f.compiler(prefix,turns=True))
            stack.enter_context(capture.touches())
            fast_lane.FastLane.arm()
            f.launch()
            stack.callback(f.stop)
            ctx=f.from_ledger()
            public={k:ctx[k] for k in ('label','members','messages')}
            report['context']=public
            lane=stack.enter_context(closing(fast_lane.FastLane(lambda:f.from_ledger()==ctx,events)))
            from aa_facts import AAContext,bind_amounts
            facts=AAContext(public)
            contract='''
账本数据
facts 是当前准确的账本，人数与参与者直接读当前值。金额只能原样使用 facts 的【字段】，写在 Text 内，自动代入单位。保留目标用户实际关心的转账，清楚表达谁要转给谁、多少钱。把参与的人和他们之间的关系画出来，让变化的对象成为画面主角，用户可以直接触摸它。用清晰的空间构图、独特的图形和有冲击力的数字排版，让界面既好看又好用。避免多余的说明、重复转账、次要统计或按钮列表。只给需要调整的对象一个明确触点，保持其他成员的位置与视觉身份，姓名写全。注意横向空间，给画面底部留白。最终版要有辨识度，拒绝通用表单风格。
修改参与者的触控契约是 <Next label="动作" intent="修改目的" patch={{账单id:"改动后完整的参与人姓名串"}} variant="quiet" style={{paddingHorizontal:0,paddingVertical:0,alignItems:"stretch"}}>自创组件</Next>。用真实的账单 id 作为键，参与人按成员顺序，英文逗号分隔，保留其他参与者。必须有 patch 且与当前不同，当前未加入才能加入，已加入才能移出。查看无需 patch。
每一屏只实现眼下的请求。不计算、展示或编写未来页面。尽量简短。
'''
            report['original_request']=request
            grounded={**public,'messages':[facts.ground_expenses(m) for m in public['messages']]}
            session=stack.enter_context(closing(TurnSession(lane,build,provider,key,facts.ground_expenses(request),grounded,TRIGGER,out,report,facts=facts,contract=contract,bind=bind_amounts)))
            rect=session.start()
            report['sync1']=lane.samples(16)
            snap('start')
            pool=stack.enter_context(ThreadPoolExecutor(1))
            with capture.film('sample'):
                try:
                    seen=set()
                    for idx in range(1,count+1):
                        pending=pool.submit(session.advance,24)
                        if not manual:
                            if idx==1:
                                sleep(1.25)
                                click(rect['x']+rect['w']/2,rect['y']+rect['h']/2,TRIGGER['label'])
                            else:
                                ev=next(e for e in reversed(events) if e['type']=='tree' and e['slot']==0 and e['revision']==session.revision)
                                items=buttons(ev)
                                for _ in range(2):
                                    if items:break
                                    f.focus()
                                    print('SCROLL to reveal choices',flush=True)
                                    f.adc('shell','input touchscreen swipe 680 1660 680 1090 530')
                                    sleep(.76)
                                    ev=next(e for e in reversed(events) if e['type']=='tree' and e['slot']==0 and e['revision']==session.revision)
                                    items=buttons(ev)
                                f.guard(bool(items),'NO_VISIBLE_CHOICE')
                                selected=choose(items,seen,[person for person in public['members'] if len(person)>1 and person in request])
                                seen.add(selected['label'])
                                # Exercise the visible action rather than the centre of a wide row.
                                anchor=selected.get('face')
                                if anchor and all(selected[k]<=anchor[k]<=selected[k]+selected[sz] for k,sz in [('x','w'),('y','h')]):
                                    target={**anchor,'w':0,'h':0}
                                else:
                                    target=selected
                                click(*capture.target(ev,target),selected['label'])
                        step=pending.result(timeout=70)
                        sleep(.55)
                        ev=next(e for e in reversed(events) if e['type']=='tree' and e['slot']==0)
                        print('TURN',idx,step['label'],'calls',len(step['calls']),'renders',len(step['renders']),
                              'last_observed_ms',round((ev['ns']-step['tap_ns'])/1e6),'content',
                              [i['label'] for i in ev['tree']['items'] if i['type']=='text'][:30],flush=True)
                        print('CHOICES',[(i['label'],round(i['y'])) for i in buttons(ev)],flush=True)
                        snap('turn'+str(idx));save()
                        if not manual:sleep(1.28 if idx<count else 2.1)
                    report['completed']=True
                except Exception as err:
                    report['failure']=str(err)[:180]
                    print('ERROR',type(err).__name__,report['failure'],flush=True)
                    snap('problem')
                    sleep(.85)
                finally:
                    save()
            if not lane.done.is_set():report['sync2']=lane.samples(16)
            f.guard(report.get('completed'),report.get('failure','INCOMPLETE'))
    finally:save()


if __name__=='__main__':
    import argparse,cerebras_edit
    parser=argparse.ArgumentParser()
    parser.add_argument('out',type=Path)
    parser.add_argument('--prefix',type=Path,required=True)
    parser.add_argument('--turns',type=int,default=4,choices=range(2,9))
    parser.add_argument('--manual',action='store_true')
    parser.add_argument('--request',default=GOAL)
    parser.add_argument('--provider',choices=('oss','deepseek'),default='oss')
    parser.add_argument('--flash-port',type=int,help='Existing loopback tunnel for DeepSeek only')
    a=parser.parse_args()
    if a.flash_port is not None and (a.provider!='deepseek' or not 1<=a.flash_port<=65535):
        parser.error('--flash-port requires DeepSeek and a valid loopback port')
    os.umask(0o077)
    aa_demo.check_artifact(aa_demo.CHAT_PACKAGE,aa_demo.HERE/'chat-source/build/chat-source.apk')
    if a.provider=='deepseek':
        from deepseek_flash import Flash
        provider=Flash(tunnel_port=a.flash_port)
        f.guard(not sys.stdin.isatty(),'PIPE_PROVIDER_CREDENTIAL')
        key=sys.stdin.readline(4096).strip()
        f.guard(bool(key),'NO_PROVIDER_CREDENTIAL')
    else:
        provider=f.ui_agent.provider
        f.guard(provider.API=='api.cerebras.ai' and provider.MODEL=='gpt-oss-120b'
                and cerebras_edit.VAULT=='op://DevSecrets/Cerebras Cloud - LiveOS Personal API/credential','WRONG_ACCOUNT')
        key=cerebras_edit.connect()
    a.out.mkdir(mode=0o700)
    test(a.out,a.prefix,key,a.turns,a.manual,a.request,provider=provider)
