import unittest
from unittest.mock import patch
from xml.etree import ElementTree as ET
import journey as j


def row(name,text="",pkg=j.SOURCE,box="[80,120][300,250]"):
    return ET.Element("node",{"resource-id":pkg+":id/"+name,"text":text,"package":pkg,"bounds":box})


def sample():
    r=ET.Element("hierarchy")
    r.extend([row("detail_screen"),row("header","机票详情"),row("demo","演示行程")])
    d={"flight":"ZZ621","from":"深圳","to":"上海","origin":"宝安机场","destination":"虹桥机场",
       "originCode":"SZX","destinationCode":"SHA","originTerminal":"T3","destinationTerminal":"T2",
       "date":"2027年3月1日  周一","duration":"2小时20分钟","depart":"22:15","arrive":"00:35"}
    r.extend(row(k,v) for k,v in d.items())
    r.append(row('day','次日到达'))
    return r,d


class ScreenTest(unittest.TestCase):
    def test_fields_are_observed_not_from_the_bundle(self):
        r,d=sample()
        r.append(row("name","Other person","elsewhere"))
        view,targets,facts=j.parse_screen(r)
        self.assertEqual(view,"detail")
        self.assertEqual(targets,[])
        self.assertEqual(facts,dict(d, dayChange="次日到达"))
        r.find("./node[@text='ZZ621']").set("text","TEST289")
        self.assertEqual(j.parse_screen(r)[2]["flight"],"TEST289")

    def test_reject_untrusted_or_incomplete(self):
        for kind,new in [('ZZ621','javascript:'),('2小时20分钟','30分钟'),('演示行程',''),('00:35','00:04')]:
            r,_=sample()
            r.find("./node[@text='"+kind+"']").set("text",new)
            with self.assertRaises(j.Failure):j.parse_screen(r)
        r,_=sample()
        r.append(row("flight","ZZ190"))
        with self.assertRaises(j.Failure):j.parse_screen(r)

    def test_clicks_match_only_the_observed_buttons(self):
        r=ET.Element("hierarchy")
        r.extend([row("home_screen"),row("header","演示行程"),row("orders","我的订单")])
        view,targets,facts=j.parse_screen(r)
        self.assertEqual((view,facts),("home",{}))
        self.assertTrue(j.contains(targets[0],222,156))
        self.assertFalse(j.contains(targets[0],26,260))


    def test_filter_shows_large_time_and_all_facts(self):
        _,facts=sample()
        draft=" ".join(facts.values())+" new Date() props.openApp(props.apps[0].packageName) props.saveData({}) useState 演示行程 出发清单 返回行程 fontSize: 52"
        self.assertEqual("",j.content_check(draft,facts))
        self.assertEqual("",j.content_check(draft.replace("fontSize: 52","size={48}"),facts))
        self.assertIn("prominent",j.content_check(draft.replace("fontSize: 52","fontSize: 13"),facts))
        self.assertIn("Missing",j.content_check(draft.replace("ZZ621",""),facts))

    def test_speech_uses_owner_selected_home_surface(self):
        _,facts=sample()
        timing={}
        with patch.object(j.milestones,"_complete",return_value="raw") as generate, \
                patch.object(j.milestones,"source",return_value="result"):
            j.create_source(None,"把机票做成卡片",facts,timing,None)
        system,user=generate.call_args.args[1]
        self.assertEqual(timing["design_surface"],"home")
        self.assertIn(j.design_for("home"),system["content"])
        self.assertIn("props.apps",system["content"])
        self.assertIn("云旅",user["content"])
        self.assertNotIn("export default",user["content"])
        self.assertIn("ZZ621",user["content"])

    def test_clock_does_not_replace_departure_as_the_hero(self):
        _,facts=sample()
        draft=' '.join(facts.values())+' useState 演示行程 出发清单 返回行程 <Now size={66}/><props.Shortcut id={pkg}/><Ink size={16}>22:15</Ink>'
        self.assertIn("prominent",j.content_check(draft,facts))
        self.assertFalse(j.content_check(draft.replace("size={16}","size={52}"),facts))
        self.assertIn("演示行程",j.content_check(draft.replace("演示行程",""),facts))
