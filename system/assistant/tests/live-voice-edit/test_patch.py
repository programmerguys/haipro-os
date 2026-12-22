import json
from unittest import TestCase
from unittest.mock import patch as mock_patch

from cerebras_patch import DESIGN, generate, generate_screen, palette_guide, patch


def edits(*pairs):
    return json.dumps({"edits": [{"find": a, "replace": b} for a, b in pairs]})


class VoiceEditTests(TestCase):
    def test_simultaneous_replacement(self):
        result, _ = patch(
            "dark light light", edits(("dark", "light"), ("light", "dark"))
        )
        self.assertEqual(result, "light dark dark")

    def test_distinct_ink_and_fill_on_matching_hex(self):
        src = "  color: '#FFFFFF',\n  backgroundColor: '#FFFFFF',\n  color: '#FFFFFF',"
        guide = palette_guide(src)
        self.assertEqual(guide.count("color: '#FFFFFF'"), 1)
        self.assertIn("backgroundColor: '#FFFFFF'", guide)
        self.assertEqual(palette_guide("not a color"), "")
        code, _ = patch(src, edits(("backgroundColor: '#FFFFFF'", "backgroundColor: '#171717'")))
        self.assertIn("color: '#FFFFFF'", code)
        self.assertIn("backgroundColor: '#171717'", code)

    def test_unknown_or_conflicting_anchor(self):
        for data in (
            "garbage",
            "{}",
            edits(),
            edits(("b", "b")),
            edits(("z", "x")),
            edits(("ab", "x"), ("ab", "y")),
            edits(("ab", "x"), ("bc", "y")),
        ):
            with self.assertRaises(ValueError):
                patch("abc", data)

    @mock_patch("cerebras_patch.http.client.HTTPSConnection")
    def test_response_uses_final_usage_and_visible_content_only(self, https):
        payload = edits(("Blue", "Green"))
        frames = [{"choices": [{"delta": {"reasoning": "not a patch"}}]}]
        frames.extend(
            {"choices": [{"delta": {"content": part}}]}
            for part in [payload[:8], payload[8:]]
        )
        frames.append(
            {
                "choices": [{"delta": {}, "finish_reason": "stop"}],
                "usage": {"prompt_tokens": 3, "completion_tokens": 7},
            }
        )
        resp = https.return_value.getresponse.return_value
        resp.status = 200
        resp.__iter__.return_value = [
            b"data: " + json.dumps(item).encode() for item in frames
        ] + [b"data: [DONE]"]
        result, stats = generate("not-a-real-key", "Change color", "Blue")
        body = json.loads(https.return_value.request.call_args.kwargs["body"])
        system, user = body["messages"]
        self.assertEqual(system["role"], "system")
        self.assertEqual(system["content"].count(DESIGN), 1)
        self.assertNotIn("No imports, external calls", system["content"])
        self.assertIn("## LocalEdit", DESIGN)
        self.assertNotIn("Feed / Panel", DESIGN)
        self.assertIn("优先", DESIGN)
        self.assertNotIn(DESIGN, user["content"])
        self.assertEqual(result, "Green")
        self.assertEqual(stats["usage"]["completion_tokens"], 7)
        self.assertNotIn("not-a-real-key", str(stats))
        self.assertTrue(https.return_value.close.called)

    @mock_patch("cerebras_patch.http.client.HTTPSConnection")
    def test_no_redirects_or_secret_in_error(self, https):
        resp = https.return_value.getresponse.return_value
        resp.status = 307
        resp.read.return_value = b"private-diagnostic-not-to-log"
        with self.assertRaisesRegex(RuntimeError, "^CEREBRAS_307_$"):
            generate("not-a-real-key", "Change color", "Blue")
        self.assertEqual(https.return_value.request.call_count, 1)

    @mock_patch("cerebras_patch.complete")
    def test_screen_returns_the_one_original_result(self, complete):
        event = {"event":"desktop", "answers":[{"answer":"test"}]}
        complete.return_value = ("export default function Desktop() {return null}", {"ms":12})
        code, _ = generate_screen("test", event, DESIGN)
        complete.assert_called_once()
        messages = complete.call_args.args[1]["messages"]
        self.assertEqual(messages[0], {"role":"system","content":DESIGN})
        self.assertEqual(json.loads(messages[1]["content"]), event)
        self.assertEqual(code, complete.return_value[0])

    @mock_patch("cerebras_patch.complete", side_effect=RuntimeError("INCOMPLETE_RESPONSE"))
    def test_screen_does_not_retry_incomplete_output(self, complete):
        with self.assertRaisesRegex(RuntimeError, "INCOMPLETE_RESPONSE"):
            generate_screen("test", {"event":"desktop"}, DESIGN)
        complete.assert_called_once()

    @mock_patch("cerebras_patch.complete")
    def test_program_revision_preserves_inputs_and_feedback(self, complete):
        event = {"event":"desktop","answers":[{"answer":"test"}]}
        complete.return_value = ("new program", {"ms":1})
        code, _ = generate_screen("test", event, DESIGN, previous="old program", feedback="Fit the main controls")
        self.assertEqual(code,"new program")
        request = complete.call_args.args[1]
        self.assertEqual([m["role"] for m in request["messages"]],["system","user","assistant","user"])
        self.assertEqual(json.loads(request["messages"][1]["content"]),event)
        self.assertEqual(request["messages"][2]["content"],"old program")
        self.assertIn("Fit the main controls",request["messages"][3]["content"])

    @mock_patch("cerebras_patch.complete")
    def test_refuses_empty_or_embedded_image_review_before_request(self, complete):
        for previous, feedback in [("code",None),("","empty"),("data:image/jpeg;base64,AB", "try again")]:
            with self.assertRaises(ValueError):
                generate_screen("test", {"event":"desktop"}, DESIGN, previous=previous,feedback=feedback)
        complete.assert_not_called()
