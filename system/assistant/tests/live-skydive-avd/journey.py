"""Two spoken instructions, on-screen synthetic itinerary, signed React Native desktop.

Run only in skydive-loop. Never read a production account or a travel database.
A Skydive navigation proposal is executed only on the current verified target.
"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from time import monotonic, monotonic_ns as ns, sleep
import argparse
import datetime
import hashlib
import json
import os
import re
import struct
import sys

import bridge
import create_live as live
import early
import fixture
import home_stream
import liveui
import measure
from os_design import design_for
import milestones
import replay
import stage_frames
import ui_agent

HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE/"flight-probe"))
import flight_probe

HOME = "org.agentos.agent"
SOURCE = "org.haipro.liveos.journey"
LAUNCH = "云旅"
SOURCE_SHA = 'ed06f6094b133dd82f4ee4431cdbcce3a35ca880d45c3c08da2a6b11641bb641'
FIELDS = {
    "flight": r"[A-Z0-9-]{3,10}", "date": r"\d{4}年\d{1,2}月\d{1,2}日\s+周[一二三四五六日]",
    "from": r"[\u4e00-\u9fffA-Za-z]{1,6}", "to": r"[\u4e00-\u9fffA-Za-z]{1,6}",
    "depart": r"\d{2}:\d{2}", "arrive": r"\d{2}:\d{2}", "origin": r"[\u4e00-\u9fffA-Za-z]{1,12}机场",
    "destination": r"[\u4e00-\u9fffA-Za-z]{1,12}机场", "originCode": r"[A-Z]{3}", "destinationCode": r"[A-Z]{3}",
    "originTerminal": r"[A-Z0-9]{1,4}", "destinationTerminal": r"[A-Z0-9]{1,4}",
    "duration":r"(?:\d+小时)?(?:\d+分钟)?"
}


class Failure(RuntimeError):
    pass


def require(ok, reason):
    if not ok:
        raise Failure(reason)


def adb(*args, timeout=12):
    require(liveui.ADB[-2:] == ["-s", "emulator-5588"], "TARGET")
    return liveui._cmd([*liveui.ADB,*args],timeout=timeout)


def focus():
    info = adb("shell","dumpsys window displays | grep mCurrentFocus").decode()
    for app in (HOME,SOURCE):
        if " u0 "+app+"/" in info:
            return app
    raise Failure("UNEXPECTED_FOCUS")


def return_home():
    if focus()==SOURCE:
        adb("shell","input keyevent KEYCODE_HOME")
        sleep(.42)
    liveui._target()


def artifact():
    liveui._target()
    loc=adb("shell","pm path "+SOURCE).decode().strip()
    require(re.fullmatch(r"package:/data/app/[a-zA-Z0-9_./=~+-]+/base\.apk",loc),"SOURCE_PATH")
    digest=adb("shell","sha256sum "+loc[8:]).decode().split()[0]
    require(digest==SOURCE_SHA,"UNVERIFIED_SOURCE_APP")


def screen(app):
    require(focus()==app,"CHANGED_BEFORE")
    data=adb("exec-out","screencap","-p")
    require(focus()==app,"CHANGED_AFTER")
    require(data.startswith(b"\x89PNG") and struct.unpack(">II",data[16:24])==(1080,2424),"GEOMETRY")
    return data


def read_screen(probe,app):
    deadline=monotonic()+2.7
    while True:
        try:
            return probe.tree(app)
        except flight_probe.ProbeError as exc:
            if str(exc) not in {"WRONG_APP","NO_ROOT","WINDOW_CHANGED","NO_TREE"} or monotonic()>deadline:
                raise
            sleep(.12)


def visible(doc):
    return " ".join(n.get(k,"") for n in doc.iter("node") for k in ("text","content-desc"))


def button(doc,label):
    for n in doc.iter("node"):
        if n.get("clickable")=="true" and label in visible(n):
            return node_box(n)
    raise Failure("NO_BUTTON")


def exercise(probe, folder, facts, report):
    def home(label):
        doc=read_screen(probe,HOME)
        (folder/(label+".png")).write_bytes(screen(HOME))
        return doc
    def press(doc,box):
        liveui._target()
        x=(box[0]+box[2])//2
        y=(box[1]+box[3])//2
        report.setdefault("interactions",[]).append(dict(x=x,y=y,host_ns=ns()))
        adb("shell","input","tap",str(x),str(y))
        sleep(.78)
    doc=home("itinerary")
    shown=visible(doc)
    required=("date","flight","from","to","depart","arrive","origin","destination","originCode",
              "destinationCode","originTerminal","destinationTerminal","duration")
    report["fields_seen"]=[k for k in required if "".join(facts[k].split()) in "".join(shown.split())]
    require(len(report["fields_seen"])==len(required),"MISSING_RENDERED_FACT")
    require("演示行程" in shown,"MISSING_DEMO_LABEL")
    press(doc,button(doc,"出发清单"))
    listed=home("list")
    back=button(listed,"返回行程")
    entries=[n for n in listed.iter("node") if n.get("clickable")=="true"
             and not any(label in visible(n) for label in ("返回行程", "全部应用", *favorites().values())) and visible(n).strip()]
    require(len(entries)>=3,"INSUFFICIENT_CHECKLIST")
    first=node_box(next((n for n in entries if any(w in visible(n) for w in ("证","行李","手机","护照","机票"))), entries[0]))
    press(listed,first)
    chosen=home("checked")
    require("1/3" in "".join(visible(chosen).split()),"NO_CHECK_FEEDBACK")
    press(chosen,button(chosen,"返回行程"))
    final=home("returned")
    require(all("".join(facts[k].split()) in "".join(visible(final).split()) for k in required),"RETURN_LOST_FIELDS")
    report['tested_checklist']=True
    report["shortcuts_seen"]=[label for label in favorites().values() if label in visible(final)]
    try:
        press(final,button(final,LAUNCH))
        require(focus()==SOURCE,"APP_NOT_OPEN")
        read_screen(probe,SOURCE)
        (folder/"app-open.png").write_bytes(screen(SOURCE))
        report["app_open_ns"]=ns()
    finally:
        report["back_ns"]=ns()
        return_home()
    sleep(.4)
    again=home("after-app")
    require(all("".join(facts[k].split()) in "".join(visible(again).split()) for k in required),"APP_RETURN_LOST_FIELDS")
    report["app_roundtrip"]=True
    press(again,button(again,"出发清单"))
    resumed=home("resumed")
    require("1/3" in "".join(visible(resumed).split()),"APP_RETURN_LOST_CHECK")
    report["retained_check"]=True
    press(resumed,button(resumed,"返回行程"))
    home("finished")
    print("checklist, app and state return verified",flush=True)
    sleep(1.1)


def node_box(node):
    bounds=tuple(map(int,re.findall(r"\d+",node.get("bounds",""))))
    require(len(bounds)==4 and 0<=bounds[0]<bounds[2]<=1080 and 0<=bounds[1]<bounds[3]<=2424,"BAD_BOUNDS")
    return bounds


def contains(rect,x,y):
    return rect[0]<=x<rect[2] and rect[1]<=y<rect[3]


def launcher_box(doc):
    for node in doc.iter("node"):
        if (node.get("package")==HOME and node.get("clickable")=="true" and
                LAUNCH in [node.get("text"),node.get("content-desc")]):
            return node_box(node)
    raise Failure("NO_APP_ICON")


def parse_screen(doc):
    """Read only native text nodes currently visible in the signed, offline source app."""
    ids={}
    labels=[]
    for node in doc.iter("node"):
        if node.get("package")!=SOURCE or node.get("password")=="true":
            continue
        prefix=SOURCE+":id/"
        name=node.get("resource-id","")
        if node.get("text"):
            labels.append(node.get("text"))
        if name.startswith(prefix):
            key=name[len(prefix):]
            require(key not in ids,"DUPLICATE_NODE")
            ids[key]=node
    require("演示行程" in labels,"UNVERIFIED_FIXTURE")
    if "home_screen" in ids and "orders" in ids:
        return "home", [node_box(ids["orders"])], {}
    if "orders_screen" in ids and "ticket" in ids:
        return "orders",[node_box(ids[k]) for k in ("ticket","order_card") if k in ids],{}
    require("detail_screen" in ids and "机票详情" in labels,"NOT_DETAIL")
    facts={}
    for name,pattern in FIELDS.items():
        require(name in ids,"MISSING_VISIBLE_FIELD")
        node_box(ids[name])
        value=ids[name].get("text","").strip()
        require(value and re.fullmatch(pattern,value),"INVALID_VISIBLE_FIELD")
        facts[name]=value
    def minutes(s):
        t=datetime.time.fromisoformat(s)
        return 60*t.hour+t.minute
    delta=(minutes(facts["arrive"])-minutes(facts["depart"]))%1440
    dur=re.fullmatch(r"(?:(\d+)小时)?(?:(\d+)分钟)?",facts["duration"])
    require(delta and delta==int(dur[1] or 0)*60+int(dur[2] or 0),"DURATION_MISMATCH")
    if "次日到达" in labels:
        facts["dayChange"]="次日到达"
    return "detail",[],facts


def source_options(path):
    """Seed only the independent demo application. No field is exported to the model here."""
    if not path:
        return []
    require(not path.is_symlink() and path.resolve().parent==Path.cwd()/"flight-lab","BAD_FIXTURE")
    source=json.loads(path.read_text())
    require(set(source)==set(FIELDS)-{"duration"},"BAD_FIXTURE")
    args=[]
    for name,value in source.items():
        pattern=r"\d{4}-\d{2}-\d{2}" if name=="date" else FIELDS[name]
        require(type(value)==str and re.fullmatch(pattern,value),"BAD_FIXTURE")
        args.extend(["--es",name,value])
    return args


class Navigation:
    def __init__(self, folder, report, probe, options):
        self.options=options
        self.probe=probe
        self.folder=folder
        self.report=report
        self.events=report["actions"]=[]
        self.view="launcher"
        self.boxes=[launcher_box(read_screen(probe, HOME))]
        self.facts=None

    def __call__(self,action):
        require(self.facts is None,"ALREADY_OPEN")
        current=HOME if self.view=="launcher" else SOURCE
        require(focus()==current,"STALE_VIEW")
        row=dict(page=self.view,kind=action["kind"],start=ns(),accepted=False)
        self.events.append(row)
        if action["kind"]=="open":
            name=action["name"].strip()
            if self.view!="launcher" or name not in (LAUNCH, "云旅旅行", "雲旅", SOURCE):
                print("declined open",self.view,flush=True)
                return None
            adb("shell","am","start","-W","-n",SOURCE+"/.MainActivity",*self.options)
        elif action["kind"]=="tap":
            x,y=action["x"],action["y"]
            row.update(x=x,y=y)
            if type(x)!=int or type(y)!=int or not any(contains(b,x,y) for b in self.boxes):
                print("declined tap",self.view,x,y,flush=True)
                return None
            if self.view=="launcher" and self.options:
                # The QA launcher may also be selected by a remote coordinate.
                # Only its verified icon can dispatch this parameterized app entry.
                row["launch_with_extras"]=True
                adb("shell","am","start","-W","-n",SOURCE+"/.MainActivity",*self.options)
            else:
                adb("shell","input","tap",str(x),str(y))
        else:
            return None
        row["accepted"]=True
        sleep(.43)
        deadline=monotonic()+2
        while focus()!=SOURCE and monotonic()<deadline:
            sleep(.1)
        while True:
            try:
                view,boxes,facts=parse_screen(read_screen(self.probe,SOURCE))
                if view != self.view or monotonic()>=deadline:
                    break
            except Failure:
                if monotonic()>=deadline: raise
            sleep(.12)
        require(view!=self.view,"NO_UI_CHANGE")
        self.view,self.boxes=view,boxes
        png=screen(SOURCE)
        (self.folder/(view+".png")).write_bytes(png)
        row.update(end=ns(),next=view,screen_sha256=hashlib.sha256(png).hexdigest())
        print("skydive",row['kind'],row["page"],view,flush=True)
        if view=="detail":
            self.facts=facts
            measure._save(self.folder/"visible.json",facts)
            return png,True
        return png



def favorites():
    # Collect visible shortcuts for continuity, never as an access policy.
    current = (HERE / "journey-home.tsx.inc").read_text()
    return dict(re.findall(r'<props\.Shortcut id="([^"]+)" label="([^"]+)"', current))


def create_source(key, request, facts, timing, channel, previous="", issue="", delta=None):
    rules=design_for("home")
    guide=rules+"\n\n"+(HERE/"journey.md").read_text()
    timing.update(design_surface="home",design_sha256=measure._sha(rules),guide_sha256=measure._sha(guide))
    user="Spoken request from Skydive:\n"+request+"\nVisible itinerary (facts only):\n"+json.dumps(dict(facts,badge="演示行程"),ensure_ascii=False)
    user+="\nCurrent Home favorites (package to display name): "+json.dumps(favorites(),ensure_ascii=False)
    user+="\n本次整屏复验目标优先。整张桌面自由重做。这版希望看到一张有航线图形的现代登机牌，比较两个城市的出发和到达，在画面上做出方向感与层次。内容合理分散到整个屏幕。四个中文应用图标、实时时钟和今日日期都要保留。让航线成为主角，尤其是出发时刻，要用独立的大号数字。逐项原样展示以上所有信息，城市、机场全名、三字码、航站楼、时刻、日期、时长、航班号和「演示行程」必须全部显示，不能缩写或漏字。点出发清单切换至清单视图，在原来的空间替换行程，不要追加到它下面。勾选显示 1/3，点返回行程只切回桌面内的行程视图。"
    messages=[{"role":"system","content":guide},{"role":"user","content":user}]
    if previous:
        messages.extend([{"role":"assistant","content":previous},
                         {"role":"user","content":"Repair only the indicated problem. Preserve the design. Full TSX only.\n"+ui_agent.describe_issue(previous,issue)[:2400]}])
    return milestones.source(milestones._complete(key,messages,delta,timing,monotonic()+25,channel=channel))


def content_check(text,facts):
    if not text:
        return "No source"
    missing=[k for k in FIELDS if "".join(facts[k].split()) not in "".join(text.split())]
    missing_facts={k:facts[k] for k in missing}
    if "演示行程" not in text:
        missing_facts["badge"]="演示行程"
    if missing_facts:
        return "Render all visible facts exactly in the module. Missing "+json.dumps(missing_facts,ensure_ascii=False)+" Keep every other fact."
    if '出发清单' not in text or not ('useState' in text or 'saveData' in text):
        return "Include 演示行程 and a working 出发清单 action, a local list that opens and closes."
    if "返回行程" not in text or re.search(r"""(?:label|accessibilityLabel)=["']返回行程["'][^>]{0,65}(?:=>\s*)?props\.openApp""",text):
        return "出发清单 must show just the checklist instead of the itinerary. Show 返回行程 only there. Its tap sets local state to restore the itinerary."
    if not re.search(r"(?:fontSize\s*:\s*|size\s*=\s*\{)(?:[4-9]\d|1\d\d)\b",text):
        return "Time is not prominent. Use a real 44dp or larger font size for the departure time and show the route as two clearly related locations. Do not create a dense list."
    if ('new Date(' not in text and '<Now' not in text) or not any(k in text for k in ('Shortcut', 'openApp', 'launchApp')):
        return "Integrate a live device clock and real application launch targets into the Home design."
    direct=re.search(r"<(?:Ink|Text|Metric)\b([^<>]*)>\s*"+re.escape(facts["depart"]),text)
    if direct and not re.search(r"(?:fontSize\s*:\s*|size\s*=\s*\{)(?:4[4-9]|[5-9]\d|1\d\d)\b",direct[1]):
        return "Time is not prominent. Give the departure itself a visible 48dp or bigger size and generous space. A small line of text is insufficient."
    return ""


def run_session(sky,key,root,first,second,report,options):
    from contextlib import ExitStack
    voice=early.Voice(False)
    events=report['events']=[]
    with replay.server(root) as worker, ThreadPoolExecutor(4) as pool, ExitStack() as cleanup:
        check=live.DesktopReview(worker)
        guard=cleanup.enter_context(early.Guard(surface="home"))
        compiler=None
        if report.get("format")=="mdx":
            import progressive
            compiler=cleanup.enter_context(progressive.Compiler())
        tls=milestones.provider.SpeechConnection()
        cleanup.callback(tls.close)
        base=(HERE/"journey-home.tsx.inc").read_text()
        require(base==liveui.source() and check(base,{"event":"desktop"},monotonic()+15)["ok"],"BASE_PRECHECK")
        probe=cleanup.enter_context(flight_probe.connected())
        nav=Navigation(root,report,probe,options)
        start=screen(HOME)
        (root/"launcher.png").write_bytes(start)
        def emit(evt):
            k=evt["type"]
            row=dict(type=k,host_ns=ns(),ms=evt.get("ms"),ns=evt.get("ns"))
            if k in ("NAV_RTC_AUDIO_END","RTC_AUDIO_END"):
                row["energy"]="energy=true" in evt.get("text","")
            if k in ("PANEL_REJECTED","RESULT","MEDIA_ERROR","CONNECT_ERROR","REMOTE","ERROR"):
                reason=evt.get("text","")
                row["category"]=reason if re.fullmatch("[a-zA-Z_]{1,50}",reason) else "other"
            events.append(row)
            if k in ("NAV_DETAIL","SPEECH_START","NAV_SPEECH_START","PANEL","DONE","NAV_FRAME","NAV_REJECTED","NAV_RTC_AUDIO_END","RTC_AUDIO_END","PANEL_REJECTED"):
                print(k,row.get("category",""),flush=True)
            if k=="SPEECH_START":
                pool.submit(tls.prepare)
            voice.emit(evt)
        send=sky.run(first,navigate=nav,followup=second)
        cleanup.callback(voice.release)
        cleanup.callback(send.close)
        send.prepare(start,emit)
        with replay.frametime.FrameProbe(root,max_seconds=120) as capture:
            report["begin_ns"]=capture.mark()
            report["phase"]="navigating"
            try:
                send(start,emit)
                require(nav.facts and nav.view=="detail" and voice.done and voice.ended and voice.request
                        and not early.withdrawn(voice.request),"NO_TERMINAL_COMMAND")
                require(all(any(e["type"]==k for e in events) for k in
                            ("NAV_DETAIL","NAV_RTC_AUDIO_END","RTC_AUDIO_END","PANEL","DONE")),"MISSING_EVENT")
                request=voice.request
                report.update(phase="generating",request_chars=len(request),request_sha=measure._sha(request))
                prior=issue=""
                previous_receipt=None
                def publish(source, stamp, final, *, on_commit=None):
                    nonlocal base,previous_receipt
                    name = f"{len(report['versions'])+1:02d}"
                    stage=dict(dir=name,source_ns=stamp,final=final,state="checked")
                    (root/name).mkdir()
                    report["versions"].append(stage)
                    report["phase"]="publishing"
                    previous_receipt=live.publish(root,worker,source,stage,base,previous_receipt,on_commit=on_commit)
                    base=source
                    return previous_receipt
                if report.get("progressive"):
                    import journey_progress
                    final=journey_progress.run(sys.modules[__name__],root,request,nav,report,pool,check,guard,tls,key,probe,publish,compiler)
                else:
                    # The provider keeps reading tokens while the UI host checks a prefix.
                    stream=home_stream.Prefix()
                    report["stream"]=stream.stats
                    for index in range(3):
                        timing={"final":True}
                        report["turns"].append(timing)
                        future=pool.submit(create_source,key,request,nav.facts,timing,tls,prior,issue,stream.push if not index else None)
                        if index==0:
                            return_home()
                            report["home_ns"]=ns()
                            preview=stream.await_candidate(future)
                            if preview:
                                prepared=early.validate(preview,check,pool,monotonic()+12,True,guard_worker=guard)
                                stream.stats["checked_ns"]=ns()
                                if not prepared.get("ok"):
                                    stream.stats["result"]="prefix_incomplete"
                                elif future.done():
                                    stream.stats["result"]="coalesced"
                                else:
                                    publish(prepared.get("prepared") or preview,stream.stats["boundary_ns"],False)
                                    stream.stats["result"]="published"
                        try:
                            prior=future.result()
                        except milestones.InvalidStream:
                            timing["invalid"]=True
                            if index==2: raise
                            continue
                        checked=early.validate(prior,check,pool,monotonic()+12,True,guard_worker=guard)
                        code=checked.get('prepared') or prior
                        issue=checked["issue"] or content_check(code,nav.facts)
                        timing["check_ns"]=ns()
                        if not issue:
                            break
                        (root/f"rejected-{index}.tsx").write_text(prior)
                        timing["rejected"]=True
                        timing["diagnostics"]=re.findall(r"\b(?:TS\d+|EARLY_[A-Z_]+)\b",issue)
                        if not checked["ok"]:
                            timing["reason"]="preflight"
                        elif issue.startswith("Render all"):
                            timing["reason"]="missing_facts"
                        else:
                            timing["reason"]="readability" if issue.startswith("Time is") else "interaction"
                        print("check failed",timing["reason"],timing["diagnostics"],flush=True)
                    else:
                        raise Failure("DRAFT_CHECK_FAILED")
                    final=publish(code,timing["completion_ns"],True)
                    report["phase"]="committed"
                    sleep(.72)
                    try:
                        exercise(probe,root,nav.facts,report)
                    except (Failure,flight_probe.ProbeError) as exc:
                        report["check_error"]=str(exc)
                        print("interaction incomplete",type(exc).__name__,str(exc)[:60],flush=True)
                if focus()==SOURCE:
                    return_home()
                capture.finish(final)
                offset=(capture.sync1["offset_ns"]+capture.sync2["offset_ns"])//2
                for stage in report["versions"]:
                    match=[m for m in capture.logmarks if m['build']==stage['build'] and m['recv_ns']>=stage['dispatch_ns']]
                    if match:stage["hot_ns"]=match[-1]["wall_ns"]-offset
                report["speech_end_ns"]=next(e["ms"]*1000000-offset for e in events if e["type"]=="SPEECH_END")
            finally:
                if focus()==SOURCE:
                    return_home()
        report["phase"]="captured"


def main():
    p=argparse.ArgumentParser()
    p.add_argument("folder",type=Path)
    p.add_argument("--mdx",action="store_true",help="generate a complete MDX Home plus a second MDX insertion")
    p.add_argument("--progressive",action="store_true",help="publish an interactive Home before continuing its JSX")
    p.add_argument("--first",type=Path,default=Path("flight-lab/find.pcm"))
    p.add_argument("--second",type=Path,default=Path("flight-lab/pin.pcm"))
    p.add_argument("--sample",type=Path,help="Offline app input only, never used as model context")
    args=p.parse_args()
    opt=source_options(args.sample)
    root=args.folder.resolve()
    require(root.parent==Path.cwd() and not root.exists(),"NEW_DIRECTORY_REQUIRED")
    os.umask(0o077)
    artifact()
    identity=live.active_account.email()
    first,second=args.first.read_bytes(),args.second.read_bytes()
    report=dict(ok=False,restored=False,progressive=args.progressive or args.mdx,format="mdx" if args.mdx else "tsx",phase="init",versions=[],turns=[],mode="synthetic-itinerary",
                audio=[dict(ms=len(c)//96,digest=hashlib.sha256(c).hexdigest()) for c in (first,second)])
    try:
        with bridge.companion() as sky:
            require(sky.single("matches",identity=identity)["matches"],"ACCOUNT")
            import cerebras_edit
            key=cerebras_edit.connect()
            adb("shell","am force-stop "+SOURCE)
            with fixture.mounted(root,empty=True,journey=True):
                try:
                    run_session(sky,key,root,first,second,report,opt)
                finally:
                    measure._save(root/"summary.json",report)
            report["restored"]=True
        result=stage_frames.analyse(root,report["versions"])
        measure._save(root/"stages.json",result)
        last=result["stages"][-1]
        report["visible_after_end_ms"]=measure._ms(last.get("visible_ns"),report["speech_end_ns"])
        report["visual_method"]=last["method"]
        report["confidence"]=last["confidence"]
        require(last.get("visible_ns") and not last["before_hot"] and not result["elapsed_limit"], "NO_MATCHING_FRAME")
        if report["progressive"]:
            import progressive
            progressive.timing_evidence(report,result["offset_ns"],round(result["clock_error_ms"]*1e6))
            first=result["stages"][0]
            report["first_after_end_ms"]=measure._ms(first.get("visible_ns"),report["speech_end_ns"])
            print("progressive",report["first_after_end_ms"],first["method"],report["overlap"],report["tokens_overlap"],flush=True)
            require(first.get("visible_ns") and not first["before_hot"] and
                    first["visible_ns"]<last["visible_ns"],"FIRST_NOT_VISIBLE")
            require(report["overlap"],"NO_OVERLAP")
        report["visual_verified"]=True
        require(report.get("tested_checklist") and report.get("app_roundtrip")
                and report.get("retained_check") and report["restored"],"INTERACTION_INCOMPLETE")
        report.update(ok=True,phase="complete")
        print("measured",report["visible_after_end_ms"],last["method"],flush=True)
    except Exception as exc:
        report["error"]=str(exc) if isinstance(exc,(Failure,live.TrialError,measure.MeasurementError,milestones.InvalidStream)) else type(exc).__name__
        trace=[(Path(f.filename).name,f.lineno) for f in __import__("traceback").extract_tb(exc.__traceback__)[-6:]]
        print("failed",report["error"],trace,flush=True)
        raise SystemExit(1) from None
    finally:
        if root.exists():
            report["restored"]=any((root/"fixture"/d/"screen.png").exists() for d in ("restore","recovery"))
            measure._save(root/"summary.json",report)

if __name__=="__main__":
    main()

