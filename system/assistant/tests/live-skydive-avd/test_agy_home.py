"""Offline adapter contracts. No device, credentials, model, or module execution."""
import hashlib
import json
import time
import unittest
from pathlib import Path
from unittest.mock import patch

import agy_home as agy


# Inert syntax fragments for checking transport boundaries.
EXPORT = "export function usePage(props) { return {count: 5} }"
CANVAS = "<Canvas>\n  <Ink>{ui.count}</Ink>\n</Canvas>"
BODY = EXPORT + "\n\n" + CANVAS
MODULE = (EXPORT + "\n\nexport default function Desktop(props: DesktopProps) {\n"
          "  const ui = usePage(props);\n  return (\n" + CANVAS + "\n  );\n}")
REPLY = dict(text=MODULE, calls=["model:1"], ms=83)


class AgyHomeTests(unittest.TestCase):
    def test_transport_preserves_js_and_canvas(self):
        self.assertEqual(agy._decode(MODULE), BODY)
        self.assertEqual(agy._decode(MODULE.replace(";", "")), BODY)
        other = "export function Decorative() {return null}\n\n"
        self.assertEqual(agy._decode(other + MODULE), other + BODY)

    def test_no_guessing_or_discarding_other_logic(self):
        for reply in ("", CANVAS, MODULE + " trailing prose", MODULE.replace("DesktopProps", "OnboardProps"),
                      MODULE.replace("const ui", "const another"),
                      MODULE.replace("return (", "track(); return ("),
                      MODULE.replace("export function usePage", "function usePage")):
            with self.subTest(reply=reply), self.assertRaisesRegex(RuntimeError, "AGY_INVALID_MDX"):
                agy._decode(reply)

    def test_only_the_original_request_reaches_event_and_no_data_leaks_to_metrics(self):
        with patch.object(agy.engine, "generate", return_value=REPLY) as call:
            source, result = agy.generate("input-example", current="old-data", issue="repair-hint",
                                          deadline=time.monotonic()+11)
        call.assert_called_once()
        event, guide = call.call_args.args
        self.assertEqual(event["event"], "desktop")
        self.assertEqual(event["answers"], [{"answer":"input-example"}])
        self.assertIn("old-data",guide)
        self.assertIn("repair-hint",guide)
        self.assertTrue(0 < call.call_args.kwargs["timeout"] <= 11)
        self.assertEqual(source, BODY)
        self.assertEqual((result["calls"],result["device_ms"]),(1,83))
        self.assertEqual(result["mdx_sha"], hashlib.sha256(BODY.encode()).hexdigest())
        self.assertLessEqual(result["start_ns"],result["request_ns"])
        self.assertLessEqual(result["request_ns"],result["completion_ns"])
        for text in ["old-data","input-example","repair-hint",EXPORT]:
            self.assertNotIn(text,json.dumps(result))

    def test_no_case_library(self):
        instructions = agy._prompt("", "")
        for case in json.loads(Path(__file__).with_name("loop-new-cases.json").read_text()):
            self.assertNotIn(case["test"], instructions)
            self.assertNotIn(case["request"], instructions)

    def test_illustrated_study_is_context_only_for_initial_design(self):
        reference=(agy.REFS / "coastal-study.mdx").read_text(encoding="utf-8")
        scene=(agy.REFS / "home-scene.md").read_text(encoding="utf-8")
        for issue in ("", "MDX_PARSE"):
            prompt=agy._prompt("", issue)
            self.assertIn(scene,prompt)
            self.assertEqual(prompt.count(reference),1)
            self.assertTrue(prompt.endswith(agy._OUTPUT))
            self.assertLess(len(prompt.encode("utf-16-le")),120000)
        for issue in ("", "TS2322"):
            prompt=agy._prompt(BODY,issue)
            self.assertNotIn(reference,prompt)
            self.assertNotIn(scene,prompt)
            self.assertIn("currentMDX",prompt)
        with patch.object(agy.engine,"generate",return_value=REPLY):
            actual,_=agy.generate("request",deadline=time.monotonic()+15)
        self.assertEqual(actual,BODY)
        self.assertNotIn(reference,actual)

    def test_input_and_expiry_before_network(self):
        with patch.object(agy.engine,"generate") as call:
            for request in [None, "  ", "a"*16001, "🌕"*8001]:
                with self.assertRaises(ValueError):
                    agy.generate(request,deadline=time.monotonic()+1)
            with self.assertRaises(ValueError):
                agy.generate("X",current="s"*60001,deadline=time.monotonic()+5)
            for deadline in (0,float("nan"),float("inf")):
                with self.assertRaises(TimeoutError):
                    agy.generate("X",deadline=deadline)
            call.assert_not_called()

    def test_expired_response_is_not_accepted(self):
        with patch.object(agy.time,"monotonic",side_effect=[1,2,6]), \
                patch.object(agy.engine,"generate",return_value=REPLY):
            with self.assertRaisesRegex(TimeoutError,"AGY_DEADLINE"):
                agy.generate("X",deadline=5)

    def test_provider_failure_propagates_without_retry(self):
        with patch.object(agy.engine,"generate",side_effect=RuntimeError("AGY_SIGN_IN_REQUIRED")) as call:
            with self.assertRaisesRegex(RuntimeError,"AGY_SIGN_IN_REQUIRED"):
                agy.generate("X",deadline=time.monotonic()+5)
            call.assert_called_once()

    def test_only_prepared_runner(self):
        with patch.object(agy.engine,"_check_target") as check, patch.object(agy.engine,"prepare") as setup, \
                patch.object(agy.engine,"_adb",return_value=b"") as adb:
            with self.assertRaisesRegex(RuntimeError,"AGY_RUNNER_MISSING"):
                agy.prepare()
            setup.assert_not_called()
            check.assert_called_once()
            adb.return_value=b"instrumentation:"+agy._RUNNER+b" (target=lab.liveos.device)\n"
            agy.prepare()
            setup.assert_called_once()
            adb.assert_called_with(["shell","pm","list","instrumentation"])


if __name__=="__main__":
    unittest.main()
