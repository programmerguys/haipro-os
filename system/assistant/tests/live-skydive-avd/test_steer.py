"""Deterministic concurrency tests. Stubbed turns never count as device evidence."""
import unittest
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch

import measure
import steer
import steer_timing


class Runtime(unittest.TestCase):
    def setUp(self):
        self.voice = steer.Voice()
        self.trace = {'received':[], 'versions':[]}
        self.published = []
        self.prompt = []
        self.emit("SPEECH_START")
        self.emit("RTC_AUDIO")

    def emit(self, kind, text=""):
        self.voice.emit(dict(type=kind, text=text))

    def add(self, text):
        self.emit("PANEL_PARTIAL", text)

    def final(self, text):
        self.emit("SPEECH_END")
        self.emit("RTC_AUDIO_END")
        self.emit("PANEL_RECEIVED")
        self.emit("PANEL", text)
        self.emit("DONE")

    def execute(self, step, *, validate=None, on_commit=None):
        def produce(b,prev,t):
            t["request_ns"]=time.monotonic_ns()
            t["first_token_ns"]=time.monotonic_ns()
            self.prompt.append((b,prev))
            text=step(b,prev)
            t["completion_ns"]=time.monotonic_ns()
            return text

        def commit(row,source):
            row["state"]="committed"
            self.published.append(source)
            if on_commit:
                on_commit(row,source)

        def confirm():
            self.assertTrue(self.voice.done)
            self.assertTrue(self.voice.request)

        with ThreadPoolExecutor(3) as pool:
            steer.drive(self.voice,pool,produce,validate or (lambda _:dict(ok=True)),commit,confirm,self.trace)
        self.trace['events']=self.voice.snapshot()

    def test_two_updates_inside_one_request_use_its_output(self):
        self.add("timer")
        def step(b,prev):
            if b.revision==1:
                self.add("use red")
                self.add("add a minute")
            elif b.revision==3:
                self.final("actually green")
            return prev + str(b.revision)
        self.execute(step)
        self.assertEqual(self.published,["134"])
        self.assertEqual(self.prompt[1][0].requests, ("timer","use red","add a minute"))
        self.assertEqual(self.prompt[-1][1],"13")
        analysis=steer_timing.analyze(self.trace)
        self.assertEqual(analysis['streaming_overlap_count'],3)
        self.assertTrue(analysis["ok"], analysis)
        self.assertNotIn("actually green", str(self.trace))
        self.assertEqual(self.trace['final_sha256'],measure._sha("134"))

    def test_steer_while_validation_in_progress(self):
        self.add("A")
        # Single-character fragments are ignored.
        self.add("first")
        second=threading.Event()
        def validate(c):
            if not c.batch.final:
                self.final("changed")
                self.assertTrue(second.wait(1))
                return {"ok":False, "issue":"outdated"}
            return {"ok":True}
        def step(b,prev):
            if b.final:
                second.set()
            return prev+str(b.revision)
        self.execute(step,validate=validate)
        self.assertEqual(self.published,['12'])
        self.assertEqual([r['state'] for r in self.trace['received']],["superseded","committed"])

    def test_publish_in_flight_does_not_block_next_model(self):
        self.add("red")
        done=threading.Event()
        def step(b,prev):
            if b.final:
                done.set()
            return prev+str(b.revision)
        def commit(row,s):
            if not row['final']:
                self.final("green")
                self.assertTrue(done.wait(1))
        self.execute(step,on_commit=commit)
        self.assertEqual(self.published,["1","12"])

    def test_dedup_preserves_change_back_and_final_confirmation(self):
        for msg in ["red", "red", "green", "red"]:
            self.add(msg)
        self.final("red")
        b=self.voice.claim(0)
        self.assertEqual(b.revisions,[1,2,3,4])
        self.assertEqual(b.requests,("red","green","red","red"))
        self.assertTrue(b.final)

    def test_cancel_during_call(self):
        self.add("draft")
        def step(b,prev):
            self.add("算了，不要做了")
            return "old"
        with self.assertRaises(measure.MeasurementError):
            self.execute(step)
        self.assertFalse(self.published)

    def test_duplicate_final_source_does_not_require_hot_cut(self):
        self.add("draft")
        def commit(r,s):
            self.final("unchanged")
        self.execute(lambda b,prev:"same",on_commit=commit)
        self.assertEqual(self.published,['same'])
        self.assertEqual(self.trace["received"][-1]["state"],"confirmed_same")

    def test_repair_only_when_current(self):
        self.final("finish")
        self.execute(lambda b,prev:"fixed" if b.issue else "bad",
                     validate=lambda c: dict(ok=c.text=="fixed",issue="bad"))
        self.assertEqual(self.published,["fixed"])
        self.assertEqual(self.trace["turns"][-1]["revisions"],[])
        self.assertEqual(self.prompt[-1][1],"bad")


    def test_failed_turn_keeps_unapplied_instructions_after_base(self):
        self.add("timer")
        def step(b,prev):
            if b.revision==1:
                self.add("green")
                return "source A"
            if b.revision==2:
                self.final("add reset")
                raise TimeoutError()
            self.assertEqual(prev,"source A")
            self.assertEqual(b.base_revision,1)
            self.assertEqual(b.revisions,[3])
            with patch.object(steer.milestones, "_complete",return_value="result") as model, \
                 patch.object(steer.milestones, "source",side_effect=lambda x:x):
                steer.generate("", "", b, prev, {})
                self.assertEqual([m["content"] for m in model.call_args.args[1][1:]],
                                 ["timer","source A","green","add reset"])
            return "final"
        self.execute(step)
        self.assertTrue(self.trace["turns"][1]["abandoned"])
        self.assertEqual(self.published,["final"])

    def test_first_turn_timeout(self):
        self.add("timer")
        def step(b,prev):
            if not b.final:
                self.final("add reset")
                raise TimeoutError()
            self.assertEqual((b.base_revision,b.requests,prev),(0,("timer","add reset"),""))
            return "final"
        self.execute(step)
        self.assertEqual(self.published,["final"])
        self.assertTrue(self.trace["turns"][0]["ended_ns"])
        self.assertNotIn("completion_ns",self.trace["turns"][0])

    def test_draft_repairs_cannot_exhaust_final(self):
        self.add("first")
        def step(b,prev):
            if b.issue and not b.final:
                self.add("second")
            return str(b.revision)+(" fixed" if b.issue else "")
        def validate(c):
            if c.batch.revision==2:
                # No more speculative retries. The final is still eligible.
                self.voice.correct(c.batch,"bad")
                self.assertIsNone(self.voice.feedback)
                self.final("finish")
            return {"ok":c.text=="3 fixed", "issue":"bad"}
        self.execute(step,validate=validate)
        self.assertEqual(self.published,["3 fixed"])
        self.assertEqual([t["kind"] for t in self.trace["turns"]],
                         ["draft","repair","draft","final","repair"])

    def test_final_failure_is_never_accepted(self):
        self.final("timer")
        with self.assertRaisesRegex(measure.MeasurementError,"FINAL_CHECK_FAILED"):
            self.execute(lambda b,p:"bad", validate=lambda _:{"ok":False,"issue":"bad"})
        self.assertFalse(self.voice.accepted)
        self.assertFalse(self.published)
        self.assertNotIn("final_validated_ns",self.trace)

    def test_cancel_stops_stream_and_unblocks_publisher(self):
        self.add("timer")
        def step(batch,previous):
            def cancelled_stream(key,args,*,deadline,on_delta):
                self.emit("CANCELLED")
                on_delta("partial")
                self.fail("Stream processing continued after cancellation")
            with patch.object(steer.milestones.provider, "complete", side_effect=cancelled_stream):
                return steer.generate("", "", batch, previous, {},
                                      on_delta=lambda _: self.voice.require_live())
        with self.assertRaisesRegex(measure.MeasurementError, "VOICE_CANCELLED"):
            self.execute(step)
        self.assertFalse(self.published)
        self.assertFalse(self.voice.accepted)

    def test_only_an_inserted_quantity_can_extend_an_unpublished_first(self):
        for first,newer in [("做个番茄钟","做个25分钟的番茄钟"),("倒计时","倒计时，三分钟"),
                            ("阅读计划","阅读计划，5页"),("做一个闹钟","做一个25分钟的闹钟"),("做个计时器","做个计时器，时长为5分钟")]:
            self.assertTrue(steer.adds_quantity(first,newer))
        for first,newer in [("做个番茄钟","改成日历"),("做个番茄钟","取消做个番茄钟"),
                            ("阅读10页","阅读5页"),("做个番茄钟","不要做个25分钟的番茄钟"),
                            ("做个番茄钟","做个番茄钟，改成蓝色"),("提醒我","提醒我，取消")]:
            self.assertFalse(steer.adds_quantity(first,newer))

    def test_quantity_during_check_does_not_block_first_or_drop_followup(self):
        self.add("倒计时")
        def validate(c):
            if c.batch.revision==1:
                self.add("倒计时，二十五分钟")
            return {"ok":True}
        def commit(row,source):
            if row["revision"]==1:
                self.assertTrue(row["pending_quantity"])
                self.final("倒计时二十五分钟，加个按钮")
        self.execute(lambda b,prev:prev+str(b.revision), validate=validate, on_commit=commit)
        self.assertEqual(self.published[0],"1")
        self.assertEqual(self.prompt[-1][0].requests[1],"倒计时，二十五分钟")
        self.assertTrue(self.published[-1].endswith('3'))

    def test_quantity_never_overrides_final_or_later_correction(self):
        self.add("倒计时")
        b=self.voice.claim(0)
        self.add("倒计时25分钟")
        self.assertTrue(self.voice.publishable(b,True))
        self.assertFalse(self.voice.publishable(b,False))
        self.add("换成日历")
        self.assertFalse(self.voice.publishable(b,True))
        self.final("倒计时25分钟")
        self.assertFalse(self.voice.publishable(b,True))

    def test_no_persistence_for_running_countdown(self):
        code="setInterval(tick,250); setDeadline(next); label=running?'暂停':'开始'; "
        self.assertIn("deadline",steer.milestones.review(code+"props.saveData({remaining});"))
        self.assertEqual(steer.milestones.review(code+"props.saveData({...props.data, deadline: next});"),"")

    def test_reserve_final_and_repair_under_burst(self):
        self.add("task")
        def step(b,prev):
            if b.revision<3:
                self.add("detail"+str(b.revision))
            elif b.revision==3:
                self.add("fourth")
            return "complete" if b.issue else str(b.revision)
        def consume_final():
            with self.voice.condition:
                self.assertTrue(self.voice.condition.wait_for(lambda:len(self.voice.requests)==4,timeout=2))
            self.final("last")
        worker=threading.Thread(target=consume_final)
        worker.start()
        try:
            self.execute(step, validate=lambda c:dict(ok=bool(c.batch.issue), issue="feedback"))
        finally:
            worker.join()
        self.assertEqual([b.revisions for b,_ in self.prompt],[[1],[2],[3],[4,5],[]])
        self.assertEqual(self.published,["complete"])

    def test_duration_default_and_captured_clock(self):
        code = """const deadline = props.data.deadline;
        const remaining = typeof props.data.remaining === 'number' ? props.data.remaining : 0;
        const seconds = running ? Math.max(0, Math.ceil((deadline-now)/1000)) : remaining;
        clock(seconds); const label=running?'暂停':'开始';"""
        self.assertIn("00:00",steer.milestones.review(code))
        self.assertEqual("",steer.milestones.review(code.replace(": 0;",": duration;")))
        self.assertIn("stale render",steer.milestones.review(
            "const now = Date.now(); setInterval(()=>{ setDisplay(compute()); },250); label=b?'暂停':'开始';"))

    def test_clock_takes_seconds(self):
        for name in ["secondsLeft","remainingSeconds","duration","remaining"]:
            self.assertIn("seconds",steer.milestones.review(f"clock({name} * 1000)"))
            self.assertEqual("",steer.milestones.review(f"clock({name})"))
        self.assertEqual("",steer.milestones.review("clock(Math.ceil((deadline-now)/1000))"))

    def test_reject_missing_ticker(self):
        self.assertIn("no live clock",steer.milestones.review(
            "const now=Date.now(); const label=running?'暂停':'开始'; clock(left);"))

    def test_repaired_first_also_checks_new_goal(self):
        self.add("阅读计划")
        first=self.voice.claim(0)
        self.voice.correct(first,"invalid import")
        repair=self.voice.claim(1)
        self.add("阅读计划，5页")
        self.assertTrue(self.voice.publishable(repair,True))
        self.add("阅读计划，6页")
        self.assertFalse(self.voice.publishable(repair,True))

    def test_guard_feedback_travels_with_next_user_revision_without_an_extra_call(self):
        self.add("first")
        batch=self.voice.claim(0)
        self.voice.rejected(batch,"zero")
        repair=self.voice.claim(1,1)
        self.assertTrue(repair.issue)
        self.voice.rejected(repair,"render-time write")
        self.add("and a button")
        new=self.voice.claim(1,1)
        self.assertEqual(new.prior_issue,"render-time write")
        self.assertFalse(new.issue)
        self.assertEqual(new.revisions,[2])
        self.assertNotIn(new.prior_issue,repr(new))
        self.final("finish")
        self.assertFalse(self.voice.claim(2,2).prior_issue)

    def test_expired_timer_add_must_clear_deadline(self):
        code = """const expired = deadline !== 0 && deadline <= now;
        const shown = running ? left : expired ? 0 : stored;
        const newRemaining = (stored || duration) + 60;
        props.saveData({...props.data, remaining: newRemaining});
        clock(shown);"""
        self.assertIn("expired deadline",steer.milestones.review(code))
        fixed = code.replace("(stored || duration)", "shown").replace(
            "remaining: newRemaining","remaining: newRemaining, deadline: 0")
        self.assertEqual("",steer.milestones.review(fixed))
        self.assertEqual("",steer.milestones.review(code.replace("remaining:","other:")))
