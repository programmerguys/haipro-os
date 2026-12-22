"""The publisher and reviewer share a process but use disjoint wire operations."""
from contextlib import contextmanager
from io import StringIO
import json
import os
import time
from types import SimpleNamespace
import unittest

import create_live as live


@contextmanager
def reviewer(reply):
    read, write = os.pipe()
    with os.fdopen(read) as out, os.fdopen(write, "w") as send:
        if reply is not None:
            send.write(json.dumps(reply)+"\n")
            send.flush()
        child = SimpleNamespace(stdin=StringIO(), stdout=out, poll=lambda:None)
        yield live.DesktopReview(child),child.stdin


class DesktopReviewTest(unittest.TestCase):
    def test_request_never_uses_the_publish_key(self):
        reply=dict(id=1,ok=True,issue="",prepared="normalized")
        with reviewer(reply) as (check,wire):
            self.assertEqual(check("draft",dict(event="desktop"),time.monotonic()+1),reply)
            self.assertEqual(json.loads(wire.getvalue()),dict(reviewSource="draft",id=1))

    def test_timeout(self):
        with reviewer(None) as (check,_):
            with self.assertRaisesRegex(live.TrialError,"REVIEW_TIMEOUT"):
                check("draft",dict(event="desktop"),0)

    def test_no_misattribution_or_failed_prepared_source(self):
        for reply in [dict(id=2,ok=True,issue=""),dict(id=True,ok=True,issue=""),
                      dict(id=1,ok=False,issue="bad",prepared="bad"),
                      dict(id=1,ok=True,issue="error"),dict(id=1,ok=True,issue="",prepared="")]:
            with reviewer(reply) as (check,_):
                with self.assertRaisesRegex(live.TrialError,"INVALID_REVIEW_RESULT"):
                    check("draft",dict(event="desktop"),time.monotonic()+1)
