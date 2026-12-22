"""Full real voice -> versioned MDX -> signed Android Home benchmark.

Synthetic requests only. Run in the existing isolated QA directory. No model
sees the case name, planned phrases, expected routing or test assertions.
"""
from __future__ import annotations
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from time import monotonic, monotonic_ns as ns, sleep, strftime
import argparse
import json
import os
import re

import active_account
import agy_home
import bridge
import early
import journey as j
import oneshot_timing
import oss_tune
import skydive_dispatch as dispatch
import ui_agent


def status(*args):
    print(strftime('%H:%M:%S'),*args,flush=True)


def ms(a,b):
    return round((b-a)/1e6,3)


def timing(row,capture):
    events={e['type']:e for e in row['events']}
    offset=(capture.sync1['offset_ns']+capture.sync2['offset_ns'])//2
    end=events['SPEECH_END']['ms']*1000000-offset
    row['speech_end_ns']=end
    row['sky_ms']=ms(events['SPEECH_END']['ns'],events['PANEL']['ns'])
    row['dispatch_ms']=ms(end,row['dispatched_ns'])
    row['model_ms']=round(sum(ms(r['start_ns'],r['end_ns']) for r in row['calls']),3)
    row['check_ms']=round(sum(ms(r['end_ns'],r.get('check_ns',r['end_ns'])) for r in row['calls']),3)
    row['hotpush_ms']=ms(row['stage']['dispatch_ns'],row['stage']['confirmed_ns'])
    return end


class Run:
    def __init__(self,root,worker,identity,key,report):
        self.root=root
        self.worker=worker
        self.identity=identity
        self.key=key
        self.report=report
        self.verify=j.live.DesktopReview(worker)
        self.previous=None
        self.source=self.launcher=j.liveui.source()
        self.index=0
        self.tls=None
        if not self.verify(self.source,{'event':'desktop'},monotonic()+15)['ok']:
            raise RuntimeError('BASE_PRECHECK')

    def save(self):
        j.measure._save(self.root/'summary.json',self.report)

    def stage(self):
        self.index+=1
        if self.index>99:
            raise RuntimeError('TOO_MANY_STAGES')
        stage=dict(dir=f'{self.index:02}',state='waiting')
        folder=self.root/stage['dir']
        folder.mkdir()
        return folder,stage

    def new_home(self):
        if self.source!=self.launcher:
            _,stage=self.stage()
            self.report['resets'].append(stage)
            self.previous=j.live.publish(self.root,self.worker,self.launcher,stage,self.source,self.previous)
            self.source=self.launcher
            sleep(.45)
        def tune(*args,**kwargs):
            return oss_tune.edit(self.key,*args,**kwargs,channel=self.tls)
        return dispatch.DesktopSession(agy_home.generate,tune,self.verify)

    def step(self,session,pcm,row):
        folder,stage=self.stage()
        row['stage']=stage
        self.save()
        with bridge.companion() as sky, closing(ui_agent.provider.SpeechConnection()) as tls, ThreadPoolExecutor(1) as pool:
            if not sky.single('matches',identity=self.identity)['matches']:
                raise RuntimeError('PERSONAL_SKYDIVE_LOGIN_REQUIRED')
            self.tls=tls
            voice=early.Voice(True)
            send=sky.run(pcm,early=True)
            def emit(event):
                voice.emit(event)
                if event['type']=='SPEECH_START' and session.head.mdx:
                    pool.submit(tls.prepare)
                if event['type'] in {'READY','SPEECH_END','PANEL','DONE','RESULT','REMOTE'}:
                    status(stage['dir'],event['type'])
            try:
                if self.source!=j.liveui.source():
                    raise RuntimeError('SOURCE_CHANGED')
                png=j.screen(j.HOME)
                row['prepare_ns']=ns()
                send.prepare(png,emit)
                row['ready_ns']=ns()
                with j.replay.frametime.FrameProbe(folder,max_seconds=180) as capture:
                    capture.mark()
                    send(png,emit)
                    row['events']=voice.snapshot()
                    final=voice.take(timeout=0)
                    if not voice.done or not any(e.get('energy') for e in row['events'] if e['type']=='RTC_AUDIO_END'):
                        raise RuntimeError('INCOMPLETE_RTC')
                    # Only QA-generated text is eligible for the local study record.
                    if re.search(r'(?i)https?://|/Users/|bearer |api[-_]?key|sk-[a-zA-Z0-9]{5,}|1[3-9]\d{9}|password|cookie|@\w+\.', final):
                        raise RuntimeError('UNEXPECTED_CONTENT')
                    row['panel']=final
                    status(stage['dir'],'intent',final[:200])
                    self.save()

                    def commit(base,revision):
                        if self.source!=(base.code or self.launcher):
                            raise RuntimeError('STALE_DOCUMENT')
                        (folder/'candidate.mdx').write_text(revision.mdx)
                        self.save()
                        self.previous=j.live.publish(self.root,self.worker,revision.code,stage,
                                                     self.source,self.previous)
                        self.source=revision.code
                        return self.previous
                    receipt=session.dispatch(voice,commit,row)
                    os.link(folder/'candidate.mdx',folder/'ready.mdx')
                    sleep(.35)
                    capture.finish(receipt)
                    start=timing(row,capture)
                    offset=(capture.sync1['offset_ns']+capture.sync2['offset_ns'])//2
                    hits=[m for m in capture.logmarks if m['build']==stage['build'] and m['recv_ns']>=stage['dispatch_ns']]
                    if hits:
                        stage['hot_ns']=hits[-1]['wall_ns']-offset
                    ref=folder/stage['dir']
                    ref.mkdir()
                    os.link(folder/'screen.png',ref/'screen.png')
                row['timing']=oneshot_timing.measure(folder,stage,dict(start_ns=start))
                row['ok']=True
                status(stage['dir'],row['route'],row['published_by'],row['sky_ms'],row['model_ms'],row['timing']['first_ms'])
            finally:
                row['events']=voice.snapshot()
                send.close()
                voice.release()
                self.save()


def restore_first(run, directory, group, session):
    """Re-test only local edits. Never regenerate, rewrite or time a stored first draft."""
    if directory.parent!=Path.cwd() or not re.fullmatch('[a-zA-Z0-9_-]+',directory.name):
        raise ValueError('INVALID_BASE_DIRECTORY')
    prior=json.loads((directory/'summary.json').read_text())
    if not prior.get('restored'):
        raise ValueError('BASE_NOT_RESTORED')
    entry=next(t for t in prior['trials'] if t.get('ok') and t.get('version')==1 and
               t.get('published_by')=='agy' and t['case']==group)
    stage=entry['stage']
    if not re.fullmatch('[0-9]{2}',stage['dir']):
        raise ValueError('INVALID_BASE_DIR')
    folder=directory/stage['dir']
    mdx=(folder/'ready.mdx').read_text()
    if dispatch.digest(mdx)!=entry['mdx_sha']:
        raise ValueError('BASE_DIGEST')
    checked,issue=dispatch.validate(mdx,run.verify,monotonic()+15)
    if issue or checked!=(folder/'ready.tsx').read_text() or dispatch.digest(checked)!=stage['sha256']:
        raise ValueError('BASE_CHECK_FAILED')
    receipt=json.loads((folder/'receipt.json').read_text())
    if receipt.get('status')!='COMMITTED' or receipt.get('buildId')!=stage['build']:
        raise ValueError('BASE_RECEIPT')
    dest,restore=run.stage()
    run.report.setdefault('reused',[]).append(dict(case=group,directory=directory.name,
                                                  mdx_sha=entry['mdx_sha'],stage=restore))
    (dest/'ready.mdx').write_text(mdx)
    run.previous=j.live.publish(run.root,run.worker,checked,restore,run.source,run.previous)
    run.source=checked
    session.head=dispatch.Revision(1,mdx,checked)
    run.save()
    sleep(.45)


def execute(root,audio,plan,key,identity,report,prior=None):
    with j.replay.server(root) as worker:
        run=Run(root,worker,identity,key,report)
        group=None
        for item in plan:
            if group!=item['case']:
                group=item['case']
                session=run.new_home()
                if prior:
                    restore_first(run,prior,group,session)
                blocked=False
            if blocked:
                continue
            pcm=(audio/item['clip']).read_bytes()
            for attempt in range(2):
                row=dict(case=group,clip=item['clip'],attempt=attempt+1,ok=False)
                report['trials'].append(row)
                status('start',item['clip'],attempt+1)
                try:
                    run.step(session,pcm,row)
                except (RuntimeError,OSError,ValueError,TimeoutError) as exc:
                    message=str(exc)
                    row['error']=message if re.fullmatch(r'[A-Z0-9_-]{2,100}|PUBLISH_[a-z-]{1,60}',message) else type(exc).__name__
                    status('failure',row['error'],[e['type'] for e in row.get('events',[])][-7:],
                           [r.get('failure') for r in row.get('calls',[])])
                    run.save()
                    if row['stage'].get('dispatch_ns') or run.source!=j.liveui.source():
                        raise
                    if 'panel' not in row and not attempt:
                        continue
                    if not session.head.mdx:
                        blocked=True
                run.save()
                break


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('directory',type=Path)
    parser.add_argument('--audio',type=Path,required=True)
    parser.add_argument('--cases',nargs='+')
    parser.add_argument('--from-first',type=Path,help='Verified prior QA run. Replay edits on its original agy MDX.')
    args=parser.parse_args()
    root=args.directory.resolve()
    audio=args.audio.resolve()
    if root.parent!=Path.cwd() or root.exists() or audio.parent!=Path.cwd() or j.liveui.ADB[-1]!='emulator-5588':
        raise ValueError('INVALID_QA_TARGET')
    plan=json.loads((audio/'plan.json').read_text())
    if args.cases:
        plan=[t for t in plan if t['case'] in args.cases]
    if args.from_first:
        plan=[item for item in plan if not item['clip'].endswith('-0.pcm')]
    if not plan or not all(re.fullmatch('[a-z]+-[0-9]+[.]pcm',t['clip']) for t in plan):
        raise ValueError('INVALID_QA_PLAN')
    identity=active_account.email()
    if identity!='hi@cyberpoetai.com' or 'liveos-warm-voice' not in ui_agent.provider.__file__:
        raise RuntimeError('PERSONAL_WORKTREE_REQUIRED')
    agy_home.prepare()
    import cerebras_edit
    key=cerebras_edit.connect()
    report=dict(trials=[],resets=[],restored=False,complete=False)
    with j.fixture.mounted(root,empty=True,journey=True):
        try:
            j.measure._save(root/'plan.json',plan)
            execute(root,audio,plan,key,identity,report,args.from_first.resolve() if args.from_first else None)
            report['complete']=True
        finally:
            j.measure._save(root/'summary.json',report)
    status('finished',json.loads((root/'summary.json').read_text())['restored'])


if __name__=='__main__':
    os.umask(0o077)
    main()
