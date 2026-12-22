"""Evidence tests with synthetic timestamps only. No calls to Android or providers."""
from copy import deepcopy
import json
import unittest

from steer_timing import analyze


def event(revision, at, final=False):
    return dict(type="PANEL" if final else "PANEL_PARTIAL", revision=revision,
                host_ns=at*1_000_000, ns=1, ms=1, text="not exported")


def call(rev, batch, start, first, end, source, result, *, final=False, kind="edit"):
    return dict(revision=rev, revisions=batch, request_ns=start*1_000_000,
                first_token_ns=first*1_000_000, completion_ns=end*1_000_000,
                base_sha=source*64, sha256=result*64, kind=kind, final=final)


def sample():
    return dict(events=[event(1, 100), event(2, 120), event(3, 160), event(4, 170, True)],
                turns=[call(1, [1], 110, 140, 200, "0", "a"),
                       call(4, [2, 3, 4], 202, 260, 399, "a", "b", final=True)])


class Evidence(unittest.TestCase):
    def test_before_and_after_first_content_coalesced(self):
        report = analyze(sample())
        self.assertTrue(report["ok"], report)
        self.assertEqual(report["max_parallel"], 1)
        self.assertEqual(report["overlap_count"], 3)
        self.assertEqual(report["streaming_overlap_count"], 2)
        self.assertTrue(all(o["consumed_next"] is True for o in report["overlaps"]))
        self.assertEqual(report["handoffs"][0]["pending"], [2, 3, 4])
        o = report["overlaps"][0]
        self.assertFalse(o["after_first_token"])
        self.assertEqual((o["elapsed_ms"],o["remaining_ms"],o["after_token_ms"]),(10,80,-20))
        self.assertEqual((o["wait_ms"],o["handoff_ms"]),(82,2))
        self.assertEqual(report["overlaps"][2]["event_type"], "PANEL")
        self.assertEqual(report["final_turn"], 2)
        self.assertNotIn("not exported", json.dumps(report))
        self.assertNotIn("a"*64, json.dumps(report))

    def test_pending_includes_late_arrivals_in_handoff(self):
        record = sample()
        record["events"][-1] = event(4, 201, True)
        report = analyze(record)
        self.assertTrue(report["ok"])
        self.assertEqual(report["overlap_count"], 2)
        self.assertEqual(report["handoffs"][0]["pending"], [2,3,4])
        record["turns"][1]["revisions"] = [2,3]
        self.assertFalse(analyze(record)["ok"])

    def test_empty_repair_consumes_nothing_and_reuses_source(self):
        record = sample()
        record["turns"].append(call(4, [], 400, 410, 420, 'b', 'c', kind='repair', final=True))
        report = analyze(record)
        self.assertTrue(report["ok"], report)
        self.assertTrue(report["handoffs"][1]["base_reused"])
        self.assertEqual(report["handoffs"][1]["pending"], [])

    def test_delayed_to_a_later_turn_fails(self):
        record = sample()
        record["turns"].insert(1, call(1, [], 200, 201, 202, 'a', 'a', kind='repair'))
        report = analyze(record)
        self.assertFalse(report["ok"])
        self.assertFalse(report["overlaps"][0]["consumed_next"])
        self.assertFalse(report["handoffs"][0]["all_pending_consumed"])
        self.assertEqual(report["overlaps"][0]["consumed_turn"], 3)

    def test_parallel_and_touching_calls(self):
        record = sample()
        record["turns"][1]["request_ns"] = 200_000_000
        self.assertTrue(analyze(record)["ok"])
        record["turns"][1]["request_ns"] -= 1
        report = analyze(record)
        self.assertFalse(report["ok"])
        self.assertFalse(report["serial"])
        self.assertEqual(report["max_parallel"], 2)

    def test_half_open_limits_cannot_prove_overlap(self):
        record = dict(events=[event(1, 100), event(4, 200, True)],
                      turns=[call(1, [1], 110, 140, 200, "0", "a"),
                             call(4, [4], 202, 260, 399, "a", "b", final=True)])
        report = analyze(record)
        self.assertTrue(report["serial"])
        self.assertFalse(report["ok"])
        self.assertEqual(report["overlap_count"], 0)
        record["events"][1] = event(4, 140, True)
        self.assertTrue(analyze(record)["ok"])
        self.assertEqual(analyze(record)["streaming_overlap_count"], 0)
        record["events"][1] = event(4, 202, True)
        self.assertFalse(analyze(record)["ok"])

    def test_unaccepted_messages_do_not_count(self):
        record = sample()
        record["events"].insert(2, dict(type="PANEL_PARTIAL", host_ns=151_000_000))
        record["events"].insert(2, dict(type="COMMAND", host_ns=152_000_000, revision=13))
        result = analyze(record)
        self.assertTrue(result["ok"])
        self.assertEqual(result["accepted_revisions"], [1,2,3,4])
        self.assertIsNone(result["run_ok"])

    def test_incomplete_hash_or_time_evidence_is_inconclusive(self):
        for key in ("sha256", "base_sha", "first_token_ns", "completion_ns",
                    "request_ns", "revision", "revisions", "kind", "final"):
            record = sample()
            del record["turns"][1][key]
            self.assertFalse(analyze(record)["ok"], key)
        record = sample()
        del record["turns"][0]["completion_ns"]
        self.assertIsNone(analyze(record)["serial"])
        self.assertIsNone(analyze(record)["max_parallel"])
        record = sample()
        del record["turns"][0]["first_token_ns"]
        self.assertIsNone(analyze(record)["overlaps"][0]["after_first_token"])

    def test_arrival_between_claim_and_request_belongs_to_next_turn(self):
        record = sample()
        # The final event arrived after turn 2 took revisions 2 and 3.
        record["events"][3] = event(4, 201, True)
        record["turns"][1].update(claimed_ns=200_000_000, revision=3,
                                   revisions=[2, 3], final=False)
        record["turns"].append(call(4,[4],400,430,460,"b","c",final=True))
        result = analyze(record)
        self.assertTrue(result["ok"], result)
        self.assertEqual(result["overlap_count"], 2)
        self.assertEqual(result["turns"][1]["pending"], [2,3])
        self.assertEqual(result["turns"][2]["pending"], [4])
        self.assertEqual(result["turns"][1]["claim_to_request_ms"], 2)
        self.assertEqual(result["handoffs"][0]["handoff_ms"], 2)
        self.assertEqual(result["handoffs"][0]["claim_gap_ms"], 0)
        self.assertEqual(result["overlaps"][0]["wait_ms"], 82)
        del record["turns"][1]["claimed_ns"]
        self.assertFalse(analyze(record)["ok"])

    def test_claim_after_request_or_invalid(self):
        for value in (None, -1, 203_000_000, True, "100"):
            record = sample()
            record["turns"][1]["claimed_ns"] = value
            self.assertFalse(analyze(record)["ok"])

    def test_abandoned_turn_never_replaces_the_last_source(self):
        row = call(2, [2], 210, 220, 240, "a", "f")
        row.update(abandoned=True, ended_ns=row.pop("completion_ns"))
        del row["first_token_ns"]
        # Even a stray sha256 on an abandoned turn is not usable.
        record = dict(events=[event(1,100),event(2,205),event(3,225),event(4,260,True)],
                      turns=[call(1,[1],101,120,200,"0","a"), row,
                             call(3,[3],241,250,270,"a","b"),
                             call(4,[4],275,280,290,"b","c",final=True)])
        result = analyze(record)
        self.assertTrue(result["ok"],result)
        self.assertTrue(result["serial"])
        self.assertEqual(result["abandoned_turns"],[2])
        self.assertEqual(result["overlap_count"],1)
        self.assertEqual(result["overlaps"][0]["revision"],4)
        self.assertEqual(result["excluded_overlaps"][0]["revision"],3)
        link = result["handoffs"][1]
        self.assertIsNone(link["base_reused"])
        self.assertEqual(link["source_turn"],1)
        self.assertTrue(link["base_matches_last_success"])
        self.assertEqual(link["handoff_ms"],1)
        self.assertEqual(link["pending"],[3])
        record["turns"][2]["base_sha"]="f"*64
        self.assertFalse(analyze(record)["ok"])
        del row["abandoned"]
        record["turns"][2]["base_sha"]="a"*64
        self.assertFalse(analyze(record)["ok"])

    def test_abandoned_first_and_failure_during_only_overlap(self):
        record = sample()
        row = record["turns"][0]
        row.update(abandoned=True, ended_ns=row.pop("completion_ns"))
        del row["first_token_ns"], row["sha256"]
        record["turns"][1]["base_sha"] = ""
        result = analyze(record)
        self.assertEqual(result["issues"], ["no_observed_overlap"])
        self.assertEqual(result["streaming_overlap_count"],0)
        self.assertTrue(result["serial"])
        self.assertIsNone(result["handoffs"][0]["source_turn"])
        row["ended_ns"] = 230_000_000
        self.assertFalse(analyze(record)["serial"])
        del row["ended_ns"]
        self.assertIsNone(analyze(record)["serial"])

    def test_abandoned_final_fails(self):
        record=sample()
        row=record["turns"][1]
        row.update(abandoned=True, ended_ns=row.pop("completion_ns"))
        result=analyze(record)
        self.assertIn("abandoned_last_turn", result["issues"])
        self.assertFalse(result["ok"])
        self.assertEqual(result["overlap_count"],0)
        self.assertEqual(result["excluded_overlaps"][0]["reason"],"abandoned_consumer")

    def test_malformed_failed_or_duplicate_data(self):
        for junk in (None, [], {}, dict(turns=[None], events=[False]), dict(events="x",turns={}),
                     dict(turns=[dict(revision=[],revisions=[[1]],base_sha=None)],events=[event(True,0)])):
            self.assertFalse(analyze(junk)["ok"])
        base = sample()
        for bad in ([],[3,2,4],[2,2,3,4],[4], [1,2,3,4]):
            record = deepcopy(base)
            record["turns"][1]["revisions"] = bad
            self.assertFalse(analyze(record)["ok"])
        for field, bad in (("base_sha","f"*64),("sha256","x"*64),("final",False),("revision",3)):
            record = deepcopy(base)
            record["turns"][1][field] = bad
            self.assertFalse(analyze(record)["ok"])
        base["events"][-1]["type"] = "PANEL_PARTIAL"
        self.assertFalse(analyze(base)["ok"])


if __name__ == "__main__":
    unittest.main()
