package events

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

var bg = context.Background()

// clock is a settable test clock.
type clock struct{ ms atomic.Int64 }

func (c *clock) now() time.Time          { return time.UnixMilli(c.ms.Load()) }
func (c *clock) set(ms int64)            { c.ms.Store(ms) }
func (c *clock) advance(d time.Duration) { c.ms.Add(d.Milliseconds()) }

func openAt(t *testing.T, path string, c *clock) *Store {
	t.Helper()
	st, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if c != nil {
		st.now = c.now
	}
	t.Cleanup(func() { _ = st.Close() })
	return st
}

func openTemp(t *testing.T) (*Store, *clock) {
	t.Helper()
	c := &clock{}
	c.set(1_700_000_000_000)
	return openAt(t, filepath.Join(t.TempDir(), FileName), c), c
}

func env(principal, id string) Envelope {
	return Envelope{
		EventID:         id,
		OriginPrincipal: principal,
		Topic:           "screen.presence",
		SemanticKey:     "presence:" + principal,
		Payload:         json.RawMessage(`{"state":"on"}`),
	}
}

func mustAppend(t *testing.T, st *Store, e Envelope) AppendResult {
	t.Helper()
	res, err := st.Append(bg, e)
	if err != nil {
		t.Fatal(err)
	}
	return res
}

func pragma(t *testing.T, st *Store, name string) string {
	t.Helper()
	var v string
	if err := st.write.QueryRowContext(bg, "PRAGMA "+name).Scan(&v); err != nil {
		t.Fatal(err)
	}
	return v
}

func TestOpenDurabilityAndPermissions(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state", "nested")
	old := umask(0o022)
	defer umask(old)
	st, err := OpenDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	mustAppend(t, st, env("machine:a", "e1")) // Forces -wal/-shm into existence.

	if st.Path() != filepath.Join(dir, FileName) {
		t.Fatalf("path %s", st.Path())
	}
	info, err := os.Stat(dir)
	if err != nil || info.Mode().Perm() != 0o700 {
		t.Fatalf("dir mode %v %v", info.Mode(), err)
	}
	for _, p := range []string{st.Path(), st.Path() + "-wal", st.Path() + "-shm"} {
		info, err := os.Stat(p)
		if err != nil {
			t.Fatal(err)
		}
		if info.Mode().Perm() != 0o600 {
			t.Fatalf("%s mode %v", p, info.Mode())
		}
	}
	for name, want := range map[string]string{
		"journal_mode": "wal",
		"synchronous":  "2",
		"foreign_keys": "1",
		"busy_timeout": "5000",
		"user_version": fmt.Sprint(SchemaVersion),
	} {
		if got := pragma(t, st, name); got != want {
			t.Errorf("PRAGMA %s = %q, want %q", name, got, want)
		}
	}
	// The read pool carries the same per-connection pragmas and is read-only.
	var sync, fk, qo string
	if err := st.read.QueryRowContext(bg, "SELECT (SELECT synchronous FROM pragma_synchronous), (SELECT foreign_keys FROM pragma_foreign_keys), (SELECT query_only FROM pragma_query_only)").Scan(&sync, &fk, &qo); err != nil {
		t.Fatal(err)
	}
	if sync != "2" || fk != "1" || qo != "1" {
		t.Fatalf("read pool pragmas synchronous=%s foreign_keys=%s query_only=%s", sync, fk, qo)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	if err := st.Close(); err != nil {
		t.Fatal("second Close:", err)
	}
}

func TestOpenRepairsLoosePermissions(t *testing.T) {
	path := filepath.Join(t.TempDir(), FileName)
	st := openAt(t, path, nil)
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0o644); err != nil {
		t.Fatal(err)
	}
	st = openAt(t, path, nil)
	info, _ := os.Stat(path)
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("mode %v", info.Mode())
	}
}

func TestOpenRefusesNewerSchema(t *testing.T) {
	path := filepath.Join(t.TempDir(), FileName)
	st := openAt(t, path, nil)
	if _, err := st.write.ExecContext(bg, "PRAGMA user_version = 99"); err != nil {
		t.Fatal(err)
	}
	st.Close()
	if _, err := Open(path); err == nil {
		t.Fatal("opened a newer schema")
	}
	if _, err := Open(path + "?mode=memory"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("query string in path: %v", err)
	}
}

func TestAppendIdempotency(t *testing.T) {
	st, c := openTemp(t)
	first := mustAppend(t, st, env("machine:a", "e1"))
	if first.Seq != 1 || first.Duplicate || first.ReceivedAtMs != c.ms.Load() {
		t.Fatalf("first %+v", first)
	}
	c.advance(time.Second)
	again := env("machine:a", "e1")
	again.Payload = json.RawMessage(`{"state":"changed"}`)
	dup := mustAppend(t, st, again)
	if dup.Seq != first.Seq || !dup.Duplicate || dup.ReceivedAtMs != first.ReceivedAtMs {
		t.Fatalf("redelivery %+v, want seq %d duplicate", dup, first.Seq)
	}
	// Same event id from a different principal is a different event.
	other := mustAppend(t, st, env("machine:b", "e1"))
	if other.Seq != 2 || other.Duplicate {
		t.Fatalf("other principal %+v", other)
	}
	w, _ := st.Watermarks(bg)
	if w.LatestSeq != 2 {
		t.Fatalf("latest %d; a duplicate must not advance seq", w.LatestSeq)
	}
	var n int
	st.read.QueryRowContext(bg, "SELECT count(*) FROM events").Scan(&n)
	if n != 2 {
		t.Fatalf("%d rows", n)
	}
	// The original payload is kept.
	ev, err := st.Get(bg, first.Seq)
	if err != nil || string(ev.Envelope.Payload) != `{"state":"on"}` {
		t.Fatalf("stored %s %v", ev.Envelope.Payload, err)
	}
	if _, err := st.Get(bg, 99); !errors.Is(err, ErrNotFound) {
		t.Fatalf("missing seq: %v", err)
	}
}

func TestAppendStoresFullEnvelope(t *testing.T) {
	st, c := openTemp(t)
	in := Envelope{
		EventID:         "e-9",
		OriginPrincipal: "machine:a",
		Topic:           "media.now_playing",
		SemanticKey:     "media:living-room-tv",
		Sensitivity:     2,
		OccurredAtMs:    1_699_999_999_000,
		Payload:         json.RawMessage(`{"title":"x"}`),
		Sig:             "reserved-sig",
	}
	res := mustAppend(t, st, in)
	ev, err := st.Get(bg, res.Seq)
	if err != nil {
		t.Fatal(err)
	}
	want := in
	want.TTLSeconds = DefaultTTLSeconds
	got, _ := json.Marshal(ev.Envelope)
	exp, _ := json.Marshal(want)
	if string(got) != string(exp) || ev.ReceivedAtMs != c.ms.Load() {
		t.Fatalf("got %s @%d, want %s", got, ev.ReceivedAtMs, exp)
	}
	var topic, key string
	var sens, ttl int
	var occurred *int64
	st.read.QueryRowContext(bg, `SELECT topic, semantic_key, sensitivity, ttl_seconds, occurred_at_ms FROM events WHERE seq = ?`, res.Seq).
		Scan(&topic, &key, &sens, &ttl, &occurred)
	if topic != in.Topic || key != in.SemanticKey || sens != 2 || ttl != DefaultTTLSeconds || occurred == nil || *occurred != in.OccurredAtMs {
		t.Fatalf("columns %s %s %d %d %v", topic, key, sens, ttl, occurred)
	}
	// Absent occurredAt is NULL, not 0.
	res2 := mustAppend(t, st, env("machine:a", "e-10"))
	occurred = nil
	st.read.QueryRowContext(bg, `SELECT occurred_at_ms FROM events WHERE seq = ?`, res2.Seq).Scan(&occurred)
	if occurred != nil {
		t.Fatalf("occurred_at_ms %v, want NULL", *occurred)
	}
	if b, _ := json.Marshal(Envelope{EventID: "x", OriginPrincipal: "p", Topic: "t"}); string(b) != `{"eventId":"x","originPrincipal":"p","topic":"t","sensitivity":0}` {
		t.Fatalf("sig must be omitempty: %s", b)
	}
}

func TestAppendRejectsInvalid(t *testing.T) {
	st, _ := openTemp(t)
	long := string(make([]byte, MaxIDLength+1))
	for name, e := range map[string]Envelope{
		"no id":        {OriginPrincipal: "p", Topic: "t"},
		"no principal": {EventID: "x", Topic: "t"},
		"no topic":     {EventID: "x", OriginPrincipal: "p"},
		"long id":      {EventID: long, OriginPrincipal: "p", Topic: "t"},
		"negative ttl": {EventID: "x", OriginPrincipal: "p", Topic: "t", TTLSeconds: -1},
		"negative sen": {EventID: "x", OriginPrincipal: "p", Topic: "t", Sensitivity: -1},
		"bad payload":  {EventID: "x", OriginPrincipal: "p", Topic: "t", Payload: json.RawMessage(`{`)},
	} {
		if _, err := st.Append(bg, e); !errors.Is(err, ErrInvalid) {
			t.Errorf("%s: %v", name, err)
		}
	}
	// The table itself refuses updates.
	mustAppend(t, st, env("p", "x"))
	if _, err := st.write.ExecContext(bg, `UPDATE events SET topic = 'y'`); err == nil {
		t.Fatal("events row updated")
	}
}

func TestSeqNeverRegressesAcrossRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), FileName)
	c := &clock{}
	c.set(1_000_000)
	st := openAt(t, path, c)
	for i := 1; i <= 3; i++ {
		mustAppend(t, st, env("p", fmt.Sprint("e", i)))
	}
	st.Close()

	st = openAt(t, path, c)
	if r := mustAppend(t, st, env("p", "e4")); r.Seq != 4 {
		t.Fatalf("after restart seq %d, want 4", r.Seq)
	}
	// Empty the table entirely, then restart: seq still continues.
	if _, err := st.Prune(bg, PrunePolicy{MaxAge: time.Millisecond, Now: c.now().Add(time.Hour)}); err != nil {
		t.Fatal(err)
	}
	if w, _ := st.Watermarks(bg); w.OldestSeq != 0 || w.LatestSeq != 4 || w.PrunedThroughSeq != 4 {
		t.Fatalf("after full prune %+v", w)
	}
	st.Close()

	st = openAt(t, path, c)
	if w, _ := st.Watermarks(bg); w.LatestSeq != 4 || w.PrunedThroughSeq != 4 {
		t.Fatalf("after restart %+v", w)
	}
	if r := mustAppend(t, st, env("p", "e5")); r.Seq != 5 {
		t.Fatalf("after emptied+restart seq %d, want 5", r.Seq)
	}
}

func TestFindLatestBySemanticKey(t *testing.T) {
	st, c := openTemp(t)
	base := c.ms.Load()
	a := env("machine:a", "e1")
	a.SemanticKey = "tv:living"
	mustAppend(t, st, a)
	c.advance(10 * time.Second)
	b := env("machine:b", "e2")
	b.SemanticKey = "tv:living"
	rb := mustAppend(t, st, b)
	other := env("machine:a", "e3")
	other.SemanticKey = "tv:bedroom"
	mustAppend(t, st, other)

	ev, ok, err := st.FindLatestBySemanticKey(bg, "tv:living", base)
	if err != nil || !ok || ev.Seq != rb.Seq || ev.Envelope.OriginPrincipal != "machine:b" {
		t.Fatalf("latest %+v %v %v", ev, ok, err)
	}
	if _, ok, _ := st.FindLatestBySemanticKey(bg, "tv:living", c.ms.Load()+1); ok {
		t.Fatal("found an event older than the window")
	}
	if _, ok, _ := st.FindLatestBySemanticKey(bg, "tv:kitchen", 0); ok {
		t.Fatal("found an unknown key")
	}
	if _, _, err := st.FindLatestBySemanticKey(bg, "", 0); !errors.Is(err, ErrInvalid) {
		t.Fatal("empty key accepted")
	}
}

func TestConsumerCursors(t *testing.T) {
	path := filepath.Join(t.TempDir(), FileName)
	c := &clock{}
	c.set(5_000)
	st := openAt(t, path, c)
	for i := 1; i <= 10; i++ {
		mustAppend(t, st, env("p", fmt.Sprint("e", i)))
	}
	if _, found, err := st.GetConsumerCursor(bg, "phone:1"); found || err != nil {
		t.Fatalf("unknown consumer found=%v %v", found, err)
	}
	cur, err := st.AckConsumer(bg, "phone:1", 7)
	if err != nil || cur.LastAckedSeq != 7 || cur.UpdatedAtMs != 5_000 {
		t.Fatalf("ack %+v %v", cur, err)
	}
	c.advance(time.Second)
	cur, err = st.AckConsumer(bg, "phone:1", 3) // Late, stale ack.
	if err != nil || cur.LastAckedSeq != 7 || cur.UpdatedAtMs != 6_000 {
		t.Fatalf("stale ack moved cursor: %+v %v", cur, err)
	}
	if _, err := st.AckConsumer(bg, "phone:1", 11); !errors.Is(err, ErrAckAhead) {
		t.Fatalf("ack beyond latest: %v", err)
	}
	if _, err := st.AckConsumer(bg, "phone:1", -1); !errors.Is(err, ErrInvalid) {
		t.Fatalf("negative ack: %v", err)
	}
	if _, err := st.AckConsumer(bg, "", 1); !errors.Is(err, ErrInvalid) {
		t.Fatalf("empty consumer: %v", err)
	}
	if _, err := st.AckConsumer(bg, "bridge:tv", 9); err != nil {
		t.Fatal(err)
	}
	st.Close()

	st = openAt(t, path, c)
	cur, found, err := st.GetConsumerCursor(bg, "phone:1")
	if err != nil || !found || cur.LastAckedSeq != 7 || cur.UpdatedAtMs != 6_000 {
		t.Fatalf("after restart %+v %v %v", cur, found, err)
	}
	if cur, _, _ := st.GetConsumerCursor(bg, "bridge:tv"); cur.LastAckedSeq != 9 {
		t.Fatalf("bridge cursor %+v", cur)
	}
	// Even after a restart a smaller ack does not rewind.
	if cur, _ := st.AckConsumer(bg, "phone:1", 1); cur.LastAckedSeq != 7 {
		t.Fatalf("rewound to %d", cur.LastAckedSeq)
	}
}

func TestCorroborations(t *testing.T) {
	st, c := openTemp(t)
	r1 := mustAppend(t, st, env("machine:a", "e1"))
	r2 := mustAppend(t, st, env("machine:a", "e2"))

	added, err := st.AddCorroboration(bg, Corroboration{EventSeq: r1.Seq, OriginPrincipal: "machine:b", EventID: "b-1", Detail: json.RawMessage(`{"sensitivity":1}`)})
	if err != nil || !added {
		t.Fatalf("add %v %v", added, err)
	}
	c.advance(time.Second)
	if added, err := st.AddCorroboration(bg, Corroboration{EventSeq: r1.Seq, OriginPrincipal: "machine:b", EventID: "b-1"}); err != nil || added {
		t.Fatalf("re-add must be a no-op: %v %v", added, err)
	}
	if added, _ := st.AddCorroboration(bg, Corroboration{EventSeq: r1.Seq, OriginPrincipal: "machine:c", EventID: "c-1", CorroboratedAtMs: c.ms.Load()}); !added {
		t.Fatal("second principal not added")
	}
	if added, _ := st.AddCorroboration(bg, Corroboration{EventSeq: r2.Seq, OriginPrincipal: "machine:b", EventID: "b-2"}); !added {
		t.Fatal("corroboration on e2 not added")
	}
	if _, err := st.AddCorroboration(bg, Corroboration{EventSeq: 99, OriginPrincipal: "machine:b", EventID: "b-9"}); !errors.Is(err, ErrNotFound) {
		t.Fatalf("missing parent: %v", err)
	}
	if _, err := st.AddCorroboration(bg, Corroboration{EventSeq: r1.Seq, OriginPrincipal: "machine:b", EventID: "b-3", Detail: json.RawMessage(`nope`)}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("bad detail: %v", err)
	}

	list, err := st.ListCorroborations(bg, r1.Seq)
	if err != nil || len(list) != 2 {
		t.Fatalf("list %+v %v", list, err)
	}
	if list[0].OriginPrincipal != "machine:b" || string(list[0].Detail) != `{"sensitivity":1}` || list[1].OriginPrincipal != "machine:c" || list[1].Detail != nil {
		t.Fatalf("list %+v", list)
	}

	// Pruning the parent cascades; the newer event's corroboration survives.
	res, err := st.Prune(bg, PrunePolicy{MaxEvents: 1})
	if err != nil || res.DeletedEvents != 1 || res.DeletedCorroborations != 2 {
		t.Fatalf("prune %+v %v", res, err)
	}
	if list, _ := st.ListCorroborations(bg, r1.Seq); len(list) != 0 {
		t.Fatalf("orphans %+v", list)
	}
	if list, _ := st.ListCorroborations(bg, r2.Seq); len(list) != 1 {
		t.Fatalf("survivor %+v", list)
	}
}
