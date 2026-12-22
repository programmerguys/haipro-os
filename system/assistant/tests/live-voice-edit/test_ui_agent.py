"""Offline tests for the bounded single-file LiveOS editor."""

import http.client
import json
import tempfile
import unittest
from unittest.mock import Mock, patch

import ui_agent


SOURCE = (
    "const title = 'Morning';\n"
    "const subtitle = 'Evening';\n"
    "export default () => <Label>{title}{subtitle}</Label>;\n"
)
FIRST = SOURCE.replace("Morning", "Dawn")
SECOND = FIRST.replace("Evening", "Dusk")


def edits(*pairs):
    return json.dumps({"edits": [{"find": a, "replace": b} for a, b in pairs]})


def verdict(issue="", **extra):
    return {"ok": not issue, "issue": issue, **extra}


class LocalEditTests(unittest.TestCase):
    def test_repairs_can_use_system_apis(self):
        for prompt in (ui_agent.DRAFT, ui_agent.EDIT):
            self.assertNotIn("No new services or capabilities", prompt)
            self.assertRegex(prompt, r"OS (?:services|APIs)")

    def test_all_edits_use_the_original_snapshot(self):
        reply = edits(("Morning", "Evening"), ("Evening", "Morning"))
        actual, lines = ui_agent.apply_edits(SOURCE, reply)
        self.assertEqual(actual.splitlines()[:2], ["const title = 'Evening';", "const subtitle = 'Morning';"])
        self.assertEqual(lines, 2)

    def test_diagnostic_handle_targets_only_the_reported_occurrence(self):
        source = "<View>\n  <Label />\n  <Label />\n</View>"
        reply = edits(("@D1", "<Label>Updated</Label>"))
        actual, lines = ui_agent.apply_edits(source, reply, problem="TS2741 L3:3 missing children")
        self.assertEqual(actual, "<View>\n  <Label />\n  <Label>Updated</Label>\n</View>")
        self.assertEqual(lines, 1)
        with self.assertRaises(ui_agent.EditError):
            ui_agent.apply_edits(source, reply)

    def test_invalid_anchor_or_scope_rejects_the_entire_batch(self):
        for pairs in (
            (("Morning", "Dawn"), ("orning", "ay")),
            (("Morning", "Dawn"), ("missing", "Dusk")),
            (("const ", "let "),),
            (("Morning", "Dawn"), ("Morning", "Day")),
            ((SOURCE, FIRST),),
        ):
            with self.subTest(pairs=pairs), self.assertRaises(ui_agent.EditError):
                ui_agent.apply_edits(SOURCE, edits(*pairs))


class EditorRunTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.work = work.name
        clock = patch.object(ui_agent, "time")
        self.clock = clock.start()
        self.addCleanup(clock.stop)
        self.clock.monotonic.return_value = 100.0
        self.model = Mock(spec=ui_agent.GPTOSS)
        self.model.draft.return_value = SOURCE
        self.model.edit.side_effect = [
            edits(("Morning", "Dawn")), edits(("Evening", "Dusk"))
        ]
        self.check = Mock(return_value=verdict())

    def generate(self, **kwargs):
        return ui_agent.run(
            {"event": "desktop"}, "Make the requested change",
            self.model, self.check, self.work, **kwargs
        )

    def test_first_valid_draft_stops_after_one_check(self):
        result = self.generate()
        self.assertEqual(result.source, SOURCE)
        self.model.draft.assert_called_once()
        self.model.edit.assert_not_called()
        self.check.assert_called_once()

    def test_failed_draft_is_repaired_in_the_same_file_with_feedback(self):
        observations = []

        def observe(row, path, checked):
            observations.append((path, path.read_text(encoding="utf-8")))

        self.check.side_effect = [verdict("TS2322 L1:7 type mismatch"), verdict()]
        result = self.generate(observe=observe)
        self.assertEqual(result.source, FIRST)
        self.model.draft.assert_called_once()
        self.model.edit.assert_called_once()
        self.assertEqual(self.model.edit.call_args.args[2], SOURCE)
        self.assertIn("TS2322", self.model.edit.call_args.args[3])
        path = observations[0][0]
        self.assertEqual(observations, [(path, SOURCE), (path, FIRST)])
        self.assertFalse(path.exists())
        self.assertEqual(self.check.call_count, 2)

    def test_existing_source_is_edited_directly_and_goal_survives_repair(self):
        self.check.side_effect = [verdict("TS2322 L2:7 type mismatch"), verdict()]
        goal = "Change both labels"
        result = self.generate(existing=SOURCE, request=goal)
        self.assertEqual(result.source, SECOND)
        self.model.draft.assert_not_called()
        calls = self.model.edit.call_args_list
        self.assertEqual([c.args[2] for c in calls], [SOURCE, FIRST])
        for call in calls:
            self.assertIn(goal, call.args[3])
        self.assertEqual([c.args[0] for c in self.check.call_args_list], [FIRST, SECOND])

    def test_no_change_to_existing_source_skips_check_and_publication(self):
        self.model.edit.side_effect = [edits()]
        result = self.generate(existing=SOURCE, request="Keep the title")
        self.assertIsNone(result.source)
        self.model.edit.assert_called_once()
        self.check.assert_not_called()

    def test_cycle_does_not_recheck_the_original_draft(self):
        self.model.edit.side_effect = [edits(("Morning", "Dawn")), edits(("Dawn", "Morning"))]
        self.check.side_effect = [verdict("first"), verdict("second")]
        result = self.generate()
        self.assertIsNone(result.source)
        self.assertEqual(self.check.call_count, 2)

    def test_same_unresolved_issue_stops_early(self):
        self.check.return_value = verdict("TS2322 L2:7 type mismatch")
        result = self.generate()
        self.assertIsNone(result.source)
        self.model.edit.assert_called_once()
        self.assertEqual(self.check.call_count, 2)

    def test_same_diagnostic_on_a_different_statement_can_still_be_fixed(self):
        self.check.side_effect = [
            verdict("TS2322 L1:7 type mismatch"), verdict("TS2322 L2:7 type mismatch"), verdict()
        ]
        self.assertEqual(self.generate().source, SECOND)

    def test_hard_limit_includes_draft_and_repair_calls(self):
        self.check.side_effect = [verdict("first"), verdict("second"), verdict("third")]
        result = self.generate()
        self.assertIsNone(result.source)
        self.model.draft.assert_called_once()
        self.assertEqual(self.model.edit.call_count, 2)
        self.assertEqual(self.check.call_count, 3)
        with self.assertRaises(ValueError):
            self.generate(max_calls=4)

    def test_failed_polish_falls_back_to_normalized_valid_source(self):
        self.check.side_effect = [verdict(prepared=FIRST), verdict("failed repair")]
        self.model.edit.side_effect = [edits(("Evening", "Dusk")), TimeoutError()]
        review = Mock(return_value="Improve the subtitle")
        result = self.generate(review=review)
        review.assert_called_once_with(FIRST)
        self.assertEqual([c.args[2] for c in self.model.edit.call_args_list], [FIRST, SECOND])
        self.assertEqual(result.source, FIRST)
        self.assertEqual(self.check.call_count, 2)

    def test_superseded_revision_discards_even_the_valid_fallback(self):
        current = Mock(return_value=True)

        def supersede(*args):
            current.return_value = False
            return edits(("Morning", "Dawn"))

        self.model.edit.side_effect = supersede
        result = self.generate(current=current, review=lambda src: "Change the title")
        self.assertIsNone(result.source)
        self.model.edit.assert_called_once()
        self.check.assert_called_once()

    def test_interrupted_stream_during_polish_preserves_valid_source(self):
        self.model.edit.side_effect = http.client.IncompleteRead(b"")
        result = self.generate(review=lambda src: "Change the title")
        self.assertEqual(result.source, SOURCE)
        self.model.edit.assert_called_once()
        self.check.assert_called_once()

    def test_review_cannot_report_success_after_deadline(self):
        def slow_review(source):
            self.clock.monotonic.return_value += 2
            return ""

        result = self.generate(seconds=1, review=slow_review)
        self.assertEqual(result.stop, "deadline")
        self.assertEqual(result.source, SOURCE)
        self.model.edit.assert_not_called()

    def test_deadline_is_shared_by_draft_and_edit(self):
        def slow_draft(*args):
            self.clock.monotonic.return_value += 0.6
            return SOURCE

        def late_edit(*args):
            self.clock.monotonic.return_value += 0.6
            return edits(("Morning", "Dawn"))

        self.model.draft.side_effect = slow_draft
        self.model.edit.side_effect = late_edit
        result = self.generate(seconds=1, review=lambda src: "Change the title")
        self.assertEqual(result.source, SOURCE)
        self.model.edit.assert_called_once()
        self.assertEqual(self.model.edit.call_args.args[-1], self.model.draft.call_args.args[-1])
        self.check.assert_called_once()



class CompilerAnchorTests(unittest.TestCase):
    def test_multiline_error_is_one_transaction(self):
        source = "const z = 1;\n" + "const k = z + z;\n"*8 + "<Bars\n  values={[1,2]}\n  max={1}\n/>\n"
        diagnostic = 'TS2322 L12:3 赋值类型不匹配。Bars 属性（? 可选）values [jsx:10-13]'
        feedback = ui_agent.describe_issue(source,diagnostic)
        schema,_ = ui_agent.edit_contract(feedback)
        self.assertEqual(schema['json_schema']['schema']['properties']['edits']['items']['properties']['find']['enum'], ['@D1','@imports'])
        clean,count = ui_agent.apply_edits(source,json.dumps({'edits':[{'find':'@D1','replace':'<Bars values={[1,2]} />'}]}),problem=diagnostic)
        self.assertEqual(count,4)
        self.assertNotIn('max=',clean)
        self.assertEqual(clean.count('Bars'),1)
        self.assertNotIn('enum',ui_agent.provider.SCHEMA['json_schema']['schema']['properties']['edits']['items']['properties']['find'])

    def test_limit_and_unknown_handle(self):
        for n in (0,-1,4,True,2.5):
            with self.assertRaises(ValueError):
                ui_agent.run({},'',None,None,None,max_calls=n)
        with self.assertRaises(ui_agent.EditError):
            ui_agent.apply_edits(SOURCE, json.dumps({'edits':[{'find':'@D99','replace':'changed'}]}),problem='TS2322 L1:3')

    def test_existing_without_changes_never_enters_checker(self):
        model=Mock()
        model.edit.return_value = '{"edits":[]}'
        checker = Mock()
        with tempfile.TemporaryDirectory() as root:
            r=ui_agent.run({'event':'desktop'},'prompt',model,checker,root,existing=SOURCE,request='keep')
        self.assertEqual(r.stop,'no_progress')
        self.assertIsNone(r.source)
        checker.assert_not_called()
        model.draft.assert_not_called()

if __name__ == "__main__":
    unittest.main()

class SnapshotEditTests(unittest.TestCase):
    def test_localized_retry_is_atomic_and_only_charges_for_changed_source(self):
        model = Mock(spec=ui_agent.GPTOSS)
        model.edit.side_effect = [edits(('missing span','new')), edits(('@L1-1',"const title = 'Dawn';"))]
        check = Mock(return_value=verdict())
        with tempfile.TemporaryDirectory() as root:
            result = ui_agent.run(dict(event='desktop'), 'p', model, check, root,
                                  existing=SOURCE, request='Change the title')
        self.assertEqual(result.source, FIRST)
        self.assertEqual(model.edit.call_count,2)
        self.assertEqual(check.call_count,1)
        self.assertEqual(result.rounds[0]['failure'],'invalid_anchor')
        self.assertNotIn('check_ms',result.rounds[0])

    def test_ambiguity_never_loops_past_one_disambiguation(self):
        model = Mock(spec=ui_agent.GPTOSS)
        model.edit.return_value=edits(('const ', ''))
        checker=Mock()
        with tempfile.TemporaryDirectory() as root:
            result=ui_agent.run(dict(event='desktop'),'p',model,checker,root,existing=SOURCE,request='update')
        self.assertEqual(result.stop,'invalid_anchor')
        self.assertEqual(len(result.rounds),2)
        self.assertIsNone(result.source)
        checker.assert_not_called()

    def test_indexed_edits_are_rejected_without_a_current_range(self):
        for addr in ['@L2-1','@L0-1','@L1-9999','@D3']:
            with self.assertRaises(ui_agent.EditError):
                ui_agent.apply_edits(SOURCE,edits((addr,'x')),indexed=True)

    def test_multiple_errors_in_same_element_have_one_handle(self):
        block='<Control\n  current={x}\n  total={y}\n/>'
        error='TS2322 L2:3 [jsx:1-4] / TS2322 L3:3 [jsx:1-4]'
        self.assertEqual(ui_agent.anchors(block,error),{'@D1':(0,block)})
