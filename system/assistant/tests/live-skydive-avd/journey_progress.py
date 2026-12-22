"""End-to-end two-part generation and a concurrent UI test on the isolated AVD."""
import re
import subprocess
from time import monotonic, monotonic_ns as ns, sleep

import early
import milestones
import progressive
import ui_agent


def clean(s):
    return ''.join(s.split())


def verify_text(j, doc, facts, keys, count):
    text=clean(j.visible(doc))
    j.require(all(clean(facts[k]) in text for k in keys), "MISSING_RENDERED_FACT")
    j.require("演示行程" in text and "出发清单" in text, "MISSING_DEMO_LABEL")
    j.require(f"{count}/3" in text, "LOST_PROGRESS")
    for name in j.favorites().values():
        j.button(doc,name)


def tap(j,report,box,label,trigger=None):
    x=(box[0]+box[2])//2
    y=(box[1]+box[3])//2
    j.require(0<x<1080 and 0<y<2424,"OFF_SCREEN")
    row=dict(label=label,x=x,y=y)
    # Android input uses the same emulated display measured by screenrecord.
    # Only integers from an actual clickable Home node enter this command.
    command=("set -e; test \"$(getprop ro.kernel.qemu)\" = 1; "
             "read -r go; test \"$go\" = tap; "
             "dumpsys window displays | grep mCurrentFocus | grep -q ' u0 org.agentos.agent/'; "
             f"date +%s%3N; cmd input tap {x} {y}; date +%s%3N")
    j.require(j.liveui.ADB[-2:]==['-s','emulator-5588'],"TARGET")
    with subprocess.Popen([*j.liveui.ADB,'shell','-T',command],
                          stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL) as proc:
        if trigger and not trigger.wait(6):
            proc.kill()
            proc.wait()
            return False
        row["host_ns"]=ns()
        try:
            raw,_=proc.communicate(b"tap\n",timeout=4)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
            raise
        j.require(proc.returncode==0,"TAP_FAILED")
    row["return_ns"]=ns()
    times=raw.decode().split()
    j.require(len(times)==2 and all(re.fullmatch(r"[0-9]{13}",t) for t in times),"TAP_CLOCK")
    row['down_ms'],row['up_ms']=map(int,times)
    report.setdefault("interactions",[]).append(row)
    print("touch",label,row['up_ms']-row['down_ms'],flush=True)
    return True


def observe(j,probe,n,seconds=1.8):
    deadline=monotonic()+seconds
    while True:
        doc=j.read_screen(probe,j.HOME)
        if f"{n}/3" in clean(j.visible(doc)):
            return doc
        if monotonic()>=deadline:
            raise j.Failure("NO_CHECK_FEEDBACK")
        sleep(.022)


def during(j,probe,folder,report,clock,facts):
    doc=observe(j,probe,0)
    verify_text(j,doc,facts,progressive.INITIAL,0)
    j.require(facts["arrive"] not in j.visible(doc),"NOT_AN_INCREMENT")
    report["first_accessible_ns"]=ns()
    tap(j,report,j.button(doc,"身份证"),"身份证")
    one=observe(j,probe,1)
    report["one_ns"]=ns()
    next_box=j.button(one,"手机")
    # Exercise a second real control when output starts arriving. This waiter
    # is independent of the network reader, checker and hot-update sender.
    if tap(j,report,next_box,"手机",trigger=clock.first):
        observe(j,probe,2)
        report["two_ns"]=ns()
        return 2
    return 1


def after(j,probe,folder,report,facts,count):
    doc=observe(j,probe,count)
    verify_text(j,doc,facts,facts.keys(),count)
    report.update(fields_seen=list(facts),shortcuts_seen=list(j.favorites().values()),tested_checklist=True)
    (folder/"itinerary.png").write_bytes(j.screen(j.HOME))
    tap(j,report,j.button(doc,j.LAUNCH),j.LAUNCH)
    try:
        # Focus can be null while entering another task. The probe waits for
        # a real, package-verified window; never take a shot in the transition.
        j.read_screen(probe,j.SOURCE)
        sleep(.65)
        (folder/"app-open.png").write_bytes(j.screen(j.SOURCE))
        report["app_open_ns"]=ns()
    finally:
        report["back_ns"]=ns()
        j.return_home()
    resumed=observe(j,probe,count)
    verify_text(j,resumed,facts,facts.keys(),count)
    (folder/"after-app.png").write_bytes(j.screen(j.HOME))
    report.update(app_roundtrip=True,retained_check=True,retained_count=count)
    print('after app',count,'of 3 retained',flush=True)


def run(j,root,request,nav,report,pool,check,guard,tls,key,probe,publish,compiler=None):
    continuation=[]
    def start(base,prior="",issue=""):
        timing={"format":report.get("format","tsx"),"phase":"more" if base else "first","final":bool(base)}
        report["turns"].append(timing)
        clock=progressive.StreamClock(timing)
        response=pool.submit(progressive.generate,key,tls,request,nav.facts,j.favorites(),timing,clock,
                             base=base,prior=prior,problem=issue)
        return response,timing,clock

    def validate(base,batch):
        for attempt in range(3):
            job,timing,clock=batch
            raw=job.result()
            try:
                if compiler:
                    doc=progressive.extend(base,raw,mdx=True) if base else progressive.document(raw)
                    source=compiler(doc)
                else:
                    source=progressive.extend(base,raw) if base else milestones.source(raw)
                    doc=source
                result=early.validate(source,check,pool,monotonic()+12,True,guard_worker=guard)
                code=result.get("prepared") or source
                issue=result["issue"] or progressive.issue_for(code,nav.facts,bool(base))
                if compiler and not base:
                    # Tell the editor about every missing fact in the same turn
                    # as a typing diagnostic, without exposing any host files.
                    extra = progressive.issue_for(source,nav.facts,False)
                    if extra and extra not in issue:
                        issue += " "+extra
                    if not re.search(r'<Now\b[^>]*\bdate\b',doc):
                        issue += " Add <Now date/> for today. Keep the flight date on the night boarding pass."
                if not issue and compiler and not base and "props.openAllApps" not in doc:
                    issue="Provide a real drawer entrance with onPress={props.openAllApps}."
                if not issue and base:
                    left,right=progressive.SLOT.split(base)
                    if not doc.startswith(left) or not doc.endswith(right):
                        issue="Keep the existing source intact."
                if not issue:
                    timing["check_ns"]=ns()
                    if compiler:
                        (root/("final.mdx" if base else "first.mdx")).write_text(doc)
                    return code,timing,doc
                issue=ui_agent.describe_issue(source,issue)[:2100] if not compiler else issue[:800]
            except milestones.InvalidStream as exc:
                issue=str(exc)
            timing.update(rejected=True,diagnostics=re.findall(r"\b(?:TS\d+|EARLY_[A-Z_]+)\b",issue))
            print("retry",timing['phase'],timing['diagnostics'],issue.split(' ',1)[0][:30],flush=True)
            (root/("reject-"+timing["phase"]+str(attempt)+(".mdx" if compiler else ".tsx"))).write_text(raw)
            if attempt==2:
                raise j.Failure("PROGRESSIVE_"+timing["phase"].upper()+"_REJECTED")
            batch=start(base,raw,issue)

    first=start("")
    # The same verified session is still running on the same AVD. Use the
    # already-connected accessibility channel for foreground readiness rather
    # than serializing another cold provider launch with inference.
    j.require(j.focus()==j.SOURCE, "DETAIL_CHANGED")
    j.adb("shell","input keyevent KEYCODE_HOME")
    j.launcher_box(j.read_screen(probe,j.HOME))
    j.require(j.focus()==j.HOME, "DESKTOP_CHANGED")
    report["home_ns"]=ns()
    code,t,base=validate("",first)
    # Dispatch the continuation at the first signed commit, before capturing
    # the reference image. Neither the tap nor a timeout gates the next call.
    publish(code,t['completion_ns'],False,on_commit=lambda:continuation.append(start(base)))
    more=continuation[0]
    interaction=pool.submit(during,j,probe,root,report,more[2],nav.facts)
    code,t,_final_source=validate(base,more)
    final=publish(code,t["completion_ns"],True)
    report["phase"]="committed"
    try:
        count=interaction.result(timeout=5)
        after(j,probe,root,report,nav.facts,count)
    except (j.Failure,j.flight_probe.ProbeError,TimeoutError) as exc:
        report["check_error"]=str(exc)
        print("incomplete",type(exc).__name__,str(exc)[:70],flush=True)
    return final
