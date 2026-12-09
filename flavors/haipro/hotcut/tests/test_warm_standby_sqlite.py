#!/usr/bin/env python3
"""Warm Standby against real SQLite: why a standby opens read-only and never writes before its active token.

The Go WriteGate (worker/worker.go) enforces "no write transaction before TActivate"; these tests pin the SQLite
behaviour that rule relies on, with the stdlib sqlite3 module and two separate connections standing in for the
active and the standby worker:

* In WAL mode a read-only standby (mode=ro, query_only) can prewarm with full scans while the active worker holds an
  open write transaction: no SQLITE_BUSY, and it sees only committed data.
* A standby that opened read-write and tried to write before activation would hit SQLITE_BUSY (the hazard the gate
  removes), and a read-only connection cannot write at all.
* After the active worker quiesces (commits, ends its transaction), the newly activated worker's first
  BEGIN IMMEDIATE succeeds at once: the handover needs no busy-wait.
"""
import os
import pathlib
import sqlite3
import tempfile
import time
import unittest


class WarmStandbySQLite(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.path = pathlib.Path(self.dir.name) / "store.db"
        setup = sqlite3.connect(self.path)
        setup.execute("PRAGMA journal_mode=WAL")
        setup.execute("CREATE TABLE events(id INTEGER PRIMARY KEY, body TEXT)")
        setup.executemany("INSERT INTO events(body) VALUES (?)", [("x" * 200,) for _ in range(5000)])
        setup.commit()
        setup.close()
        # The active worker: read-write, autocommit off, busy timeout 0 so contention shows up as an error.
        self.active = sqlite3.connect(self.path, timeout=0, isolation_level=None)

    def tearDown(self):
        self.active.close()
        self.dir.cleanup()

    def standby(self):
        conn = sqlite3.connect(f"file:{self.path}?mode=ro", uri=True, timeout=0, isolation_level=None)
        conn.execute("PRAGMA query_only=1")
        return conn

    def test_read_only_prewarm_never_busy_during_active_write(self):
        self.active.execute("BEGIN IMMEDIATE")
        self.active.execute("INSERT INTO events(body) VALUES ('uncommitted')")
        standby = self.standby()
        started = time.perf_counter()
        for _ in range(20):
            (count,) = standby.execute("SELECT count(*) FROM events").fetchone()
            standby.execute("SELECT sum(length(body)) FROM events").fetchone()
        elapsed = (time.perf_counter() - started) * 1000
        self.assertEqual(count, 5000, "the standby sees committed data only")
        self.active.execute("COMMIT")
        (count,) = standby.execute("SELECT count(*) FROM events").fetchone()
        self.assertEqual(count, 5001, "and the next read sees the commit")
        standby.close()
        print(f"read-only prewarm: 40 full scans in {elapsed:.1f} ms while the active worker held a write transaction")

    def test_writing_before_activation_is_the_busy_hazard(self):
        self.active.execute("BEGIN IMMEDIATE")
        self.active.execute("INSERT INTO events(body) VALUES ('active')")
        naive = sqlite3.connect(self.path, timeout=0, isolation_level=None)
        with self.assertRaises(sqlite3.OperationalError) as busy:
            naive.execute("BEGIN IMMEDIATE")
        self.assertIn("locked", str(busy.exception))
        naive.close()
        standby = self.standby()
        with self.assertRaises(sqlite3.OperationalError) as readonly:
            standby.execute("INSERT INTO events(body) VALUES ('standby')")
        self.assertRegex(str(readonly.exception), "readonly|read-only|query_only")
        standby.close()
        self.active.execute("COMMIT")

    def test_quiesce_then_activate_hands_writes_over_without_waiting(self):
        self.active.execute("BEGIN IMMEDIATE")
        self.active.execute("INSERT INTO events(body) VALUES ('last write of the old worker')")
        standby = self.standby()
        standby.execute("SELECT count(*) FROM events").fetchone()  # warm
        # Quiesce: the old worker commits and closes its write side.
        self.active.execute("COMMIT")
        self.active.close()
        # Activation: the new worker opens its write connection; the first write transaction starts at once.
        started = time.perf_counter()
        new_active = sqlite3.connect(self.path, timeout=0, isolation_level=None)
        new_active.execute("BEGIN IMMEDIATE")
        new_active.execute("INSERT INTO events(body) VALUES ('first write of the new worker')")
        new_active.execute("COMMIT")
        took = (time.perf_counter() - started) * 1000
        rows = [r[0] for r in standby.execute("SELECT body FROM events ORDER BY id DESC LIMIT 2")]
        self.assertEqual(rows, ["first write of the new worker", "last write of the old worker"])
        standby.close()
        new_active.close()
        self.active = sqlite3.connect(self.path)
        print(f"write handover after quiesce: first BEGIN IMMEDIATE + commit in {took:.2f} ms, no SQLITE_BUSY")


if __name__ == "__main__":
    os.environ.setdefault("PYTHONDONTWRITEBYTECODE", "1")
    unittest.main()
