"""Model-to-frame benchmark for an isolated AVD. One response per text case.

Run inside the QA root, with the environment described by README.md.
All case-specific tests are kept out of the model messages. Warmup uses
the unmodified launcher. No generated code is run on the host.
"""
from contextlib import closing
from pathlib import Path
from time import monotonic,monotonic_ns as ns,sleep
import argparse
import hashlib
import json
import os
import re

import journey as j
import mdx_screen
import oneshot_timing
import single_pass
import ui_agent

HERE = Path(__file__).resolve().parent
PLAN = HERE/'oneshot-cases.json'


def model_event(case):
    return {'event':'desktop','context':{'language':'zh-CN'},
            'answers':[{'answer':case['request']}],
            'capabilities':dict(touch=True,voice=False,publicImageSearch=False)}


def write(path, value):
    j.measure._save(path,value)


def fingerprint(value):
    return hashlib.sha256(value.encode()).hexdigest()


def plan(path=PLAN):
    cases=json.loads(path.read_text())
    if len({item["id"] for item in cases})!=len(cases) or not all(
        re.fullmatch('[a-z]+',item['id']) and item['request'] for item in cases):
        raise ValueError("INVALID_BENCHMARK_PLAN")
    return cases


def execute(root,cases,key,report):
    # This is the same personal installed environment as other Home runs. No
    # flight data, narration, prior answer, illustrative program or screenshot
    # reaches the model. The menu and demo apps are available via DesktopProps.
    with j.replay.server(root) as child:
        editor=mdx_screen.MDXModel(ui_agent,key)
        verify=j.live.DesktopReview(child)
        base=j.liveui.source()
        assert verify(base,{"event":"desktop"},monotonic()+15)['ok']
        previous=None
        last=None
        for index,case in enumerate(cases,1):
            if last is not None:
                sleep(max(0,last+15.5-monotonic()))
            assert report['guide']==fingerprint(single_pass.instructions())
            name=f"{index:02d}"
            folder=root/name
            folder.mkdir()
            trial={'case':case['id'],'dir':name,'load':os.getloadavg()}
            report['trials'].append(trial)
            event=model_event(case)
            stage=None
            def observe(row,times,mdx,issue):
                trial.update(row=row,events=times)
                assert times['calls']==1 and times['guide_hash']==report['guide']
                if mdx:
                    (folder/'first.mdx').write_text(mdx)
                    trial['mdx_sha']=fingerprint(mdx)
                if issue:trial['issue']=issue[:540]
            def check(code,evt,deadline):
                return verify(code,{'event':'desktop'},deadline)
            print('case',name,case['id'],flush=True)
            with j.replay.frametime.FrameProbe(folder,max_seconds=65) as monitor:
                with closing(ui_agent.provider.SpeechConnection()) as channel:
                    channel.prepare()
                    monitor.mark()
                    last=monotonic()
                    result=editor.single_home(event,check,current=lambda:True,observe=observe,channel=channel)
                trial['stop']=result.stop
                write(folder/'report.json',trial)
                if result.source:
                    stage={'dir':name,'state':'checked'}
                    trial['stage']=stage
                    try:
                        receipt=j.live.publish(root,child,result.source,stage,base,previous)
                    except Exception:
                        write(folder/'report.json',trial)
                        raise
                    previous=receipt
                    base=result.source
                    sleep(.35)
                    monitor.finish(receipt)
                    offset=(monitor.sync1["offset_ns"]+monitor.sync2["offset_ns"])//2
                    matches=[m for m in monitor.logmarks if m["build"]==stage["build"] and
                             m['recv_ns']>=stage['dispatch_ns']]
                    if matches:stage['hot_ns']=matches[-1]['wall_ns']-offset
                    # Stage references use a numerical subdirectory. Reuse the
                    # exact same PNG via a hard link, never synthesize a frame.
                    ref=folder/name
                    ref.mkdir()
                    os.link(folder/'screen.png',ref/'screen.png')
            trial['timing']=oneshot_timing.measure(folder,stage,trial['events'])
            write(folder/'report.json',trial)
            write(root/'summary.json',report)
            print('result',trial['case'],trial['stop'],trial['row'],
                  trial['timing']['first_ms'],trial['timing']['method'],
                  trial.get('issue','')[:100],flush=True)


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('directory',type=Path)
    parser.add_argument('--batch',choices=['cases','fresh','final','demo-holdout'],default='cases')
    args=parser.parse_args()
    path=HERE/('oneshot-'+args.batch+'.json')
    root=args.directory.resolve()
    assert root.parent==Path.cwd() and not root.exists()
    assert j.liveui.ADB[-1]=='emulator-5588'
    j.liveui._target()
    cases=plan(path)
    guide=single_pass.instructions()
    report={'model':ui_agent.provider.MODEL,'quality':'oneshot','restored':False,
            'plan_sha':fingerprint(path.read_text()),'guide':fingerprint(guide),'trials':[]}
    import cerebras_edit
    key=cerebras_edit.connect()
    with j.fixture.mounted(root,empty=True,journey=True):
        try:
            (root/'instructions.md').write_text(guide)
            (root/'plan.json').write_bytes(path.read_bytes())
            execute(root,cases,key,report)
            report['complete']=len(cases)==len(report['trials'])
        finally:
            write(root/'summary.json',report)


if __name__=='__main__':
    os.umask(0o077)
    main()
