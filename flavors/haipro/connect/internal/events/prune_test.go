package events

import (
	"errors"
	"fmt"
	"path/filepath"
	"testing"
	"time"
)

// appendN appends n events one second apart and returns their seqs.
func appendN(t *testing.T, st *Store, c *clock, n int) []int64 {
	t.Helper()
	seqs := make([]int64, n)
	for i := range seqs {
		seqs[i] = mustAppend(t, st, env("p", fmt.Sprintf("e%d-%d", c.ms.Load(), i))).Seq
		c.advance(time.Second)
	}
	return seqs
}

func seqsOf(p Page) []int64 {
	out := make([]int64, len(p.Events))
	for i, ev := range p.Events {
		out[i] = ev.Seq
	}
	return out
}

func eq(a, b []int64) bool { return fmt.Sprint(a) == fmt.Sprint(b) }

func TestReadAfterFreshLog(t *testing.T) {
	st, c := openTemp(t)
	p, err := st.ReadAfter(bg, 0, 0)
	if err != nil || p.Truncated || len(p.Events) != 0 || p.NextSeq != 0 || p.LatestSeq != 0 || p.More {
		t.Fatalf("empty log %+v %v", p, err)
	}
	appendN(t, st, c, 5)
	p, _ = st.ReadAfter(bg, 0, 2)
	if p.Truncated || !eq(seqsOf(p), []int64{1, 2}) || p.NextSeq != 2 || !p.More || p.LatestSeq != 5 || p.OldestSeq != 1 {
		t.Fatalf("page1 %+v", p)
	}
	p, _ = st.ReadAfter(bg, p.NextSeq, 10)
	if !eq(seqsOf(p), []int64{3, 4, 5}) || p.NextSeq != 5 || p.More {
		t.Fatalf("page2 %+v", p)
	}
	p, _ = st.ReadAfter(bg, 5, 10)
	if len(p.Events) != 0 || p.NextSeq != 5 || p.Truncated {
		t.Fatalf("caught up %+v", p)
	}
	if _, err := st.ReadAfter(bg, -1, 1); !errors.Is(err, ErrInvalid) {
		t.Fatalf("negative afterSeq: %v", err)
	}
	if p, _ := st.ReadAfter(bg, 0, MaxReadLimit*10); len(p.Events) != 5 {
		t.Fatalf("limit clamp %+v", p)
	}
}

func TestPruneByAge(t *testing.T) {
	st, c := openTemp(t)
	start := c.now()
	appendN(t, st, c, 10) // Received at start+0s .. start+9s.
	// Keep events received within 5s of start+9s: seq 6..10 (start+4s is outside).
	res, err := st.Prune(bg, PrunePolicy{MaxAge: 5 * time.Second, Now: start.Add(9*time.Second + time.Millisecond)})
	if err != nil || res.DeletedEvents != 5 || res.PrunedThroughSeq != 5 {
		t.Fatalf("prune %+v %v", res, err)
	}
	if w, _ := st.Watermarks(bg); w.OldestSeq != 6 || w.LatestSeq != 10 || w.PrunedThroughSeq != 5 {
		t.Fatalf("watermarks %+v", w)
	}
	// Idempotent: the same policy deletes nothing more.
	if res, _ := st.Prune(bg, PrunePolicy{MaxAge: 5 * time.Second, Now: start.Add(9*time.Second + time.Millisecond)}); res.DeletedEvents != 0 || res.PrunedThroughSeq != 5 {
		t.Fatalf("second prune %+v", res)
	}
	// Zero Now uses the store clock (start+10s): seq 6 was received exactly at
	// the window edge (start+5s) and stays.
	if res, _ := st.Prune(bg, PrunePolicy{MaxAge: 5 * time.Second}); res.DeletedEvents != 0 {
		t.Fatalf("store clock prune %+v", res)
	}
}

func TestPruneByAgeKeepsPrefixUnderClockStep(t *testing.T) {
	st, c := openTemp(t)
	appendN(t, st, c, 3)  // seq 1..3 at t0..t0+2s
	c.advance(-time.Hour) // The server clock stepped back.
	appendN(t, st, c, 1)  // seq 4 looks an hour old
	c.advance(time.Hour + 10*time.Second)
	appendN(t, st, c, 1) // seq 5
	// MaxAge would select seq 4 alone, but deletion stays a prefix: 4 is
	// older than the window yet seq 1..3 before it are too, so 1..4 go.
	res, err := st.Prune(bg, PrunePolicy{MaxAge: 5 * time.Second})
	if err != nil || res.PrunedThroughSeq != 4 || res.DeletedEvents != 4 {
		t.Fatalf("prune %+v %v", res, err)
	}
	// Conversely, an in-window event never lets an older-looking later one go.
	st2, c2 := openTemp(t)
	appendN(t, st2, c2, 2) // seq 1,2
	c2.advance(-time.Hour)
	appendN(t, st2, c2, 1) // seq 3, looks old
	c2.advance(time.Hour)
	res, _ = st2.Prune(bg, PrunePolicy{MaxAge: 30 * time.Minute})
	if res.PrunedThroughSeq != 0 || res.DeletedEvents != 0 {
		t.Fatalf("hole punched: %+v", res)
	}
}

func TestPruneByCountAndCombined(t *testing.T) {
	st, c := openTemp(t)
	start := c.now()
	appendN(t, st, c, 10)
	res, err := st.Prune(bg, PrunePolicy{MaxEvents: 4})
	if err != nil || res.DeletedEvents != 6 || res.PrunedThroughSeq != 6 {
		t.Fatalf("count prune %+v %v", res, err)
	}
	if res, _ := st.Prune(bg, PrunePolicy{MaxEvents: 100}); res.DeletedEvents != 0 || res.PrunedThroughSeq != 6 {
		t.Fatalf("generous count %+v", res)
	}
	// Combined: count alone keeps 3 (deletes 7), age alone deletes through 8; the larger wins.
	res, err = st.Prune(bg, PrunePolicy{MaxEvents: 3, MaxAge: 2 * time.Second, Now: start.Add(10 * time.Second)})
	if err != nil || res.PrunedThroughSeq != 8 || res.DeletedEvents != 2 {
		t.Fatalf("combined age-wins %+v %v", res, err)
	}
	res, err = st.Prune(bg, PrunePolicy{MaxEvents: 1, MaxAge: time.Hour, Now: start.Add(10 * time.Second)})
	if err != nil || res.PrunedThroughSeq != 9 || res.DeletedEvents != 1 {
		t.Fatalf("combined count-wins %+v %v", res, err)
	}
	for _, bad := range []PrunePolicy{{}, {MaxEvents: -1}, {MaxAge: -time.Second}} {
		if _, err := st.Prune(bg, bad); !errors.Is(err, ErrInvalid) {
			t.Fatalf("policy %+v: %v", bad, err)
		}
	}
}

func TestReadAfterTruncatedBoundaries(t *testing.T) {
	path := filepath.Join(t.TempDir(), FileName)
	c := &clock{}
	c.set(1_000_000)
	st := openAt(t, path, c)
	appendN(t, st, c, 10)
	if _, err := st.Prune(bg, PrunePolicy{MaxEvents: 6}); err != nil { // pruned_through = 4
		t.Fatal(err)
	}

	cases := []struct {
		after     int64
		truncated bool
		want      []int64
		next      int64
	}{
		{0, true, []int64{5, 6, 7, 8, 9, 10}, 10},
		{3, true, []int64{5, 6, 7, 8, 9, 10}, 10},  // afterSeq < prunedThrough
		{4, false, []int64{5, 6, 7, 8, 9, 10}, 10}, // == prunedThrough: nothing missed
		{5, false, []int64{6, 7, 8, 9, 10}, 10},    // > prunedThrough
		{10, false, nil, 10},
	}
	for _, tc := range cases {
		p, err := st.ReadAfter(bg, tc.after, 100)
		if err != nil {
			t.Fatal(err)
		}
		if p.Truncated != tc.truncated || !eq(seqsOf(p), tc.want) || p.NextSeq != tc.next || p.PrunedThroughSeq != 4 || p.OldestSeq != 5 || p.LatestSeq != 10 {
			t.Errorf("after %d: %+v (seqs %v)", tc.after, p, seqsOf(p))
		}
	}
	// A truncated page with a small limit starts at the oldest survivor.
	if p, _ := st.ReadAfter(bg, 1, 2); !p.Truncated || !eq(seqsOf(p), []int64{5, 6}) || p.NextSeq != 6 || !p.More {
		t.Fatalf("truncated small page %+v", p)
	}

	// Prune everything, restart, and read: empty but truncated, no regression to 0.
	if _, err := st.Prune(bg, PrunePolicy{MaxAge: time.Millisecond, Now: c.now().Add(time.Hour)}); err != nil {
		t.Fatal(err)
	}
	st.Close()
	st = openAt(t, path, c)
	p, err := st.ReadAfter(bg, 7, 100)
	if err != nil || !p.Truncated || len(p.Events) != 0 || p.NextSeq != 10 || p.LatestSeq != 10 || p.PrunedThroughSeq != 10 || p.OldestSeq != 0 || p.More {
		t.Fatalf("emptied log after restart %+v %v", p, err)
	}
	if p, _ := st.ReadAfter(bg, 10, 100); p.Truncated || p.NextSeq != 10 {
		t.Fatalf("caught-up consumer on emptied log %+v", p)
	}
	// New writes continue above the watermark and a caught-up consumer sees them untruncated.
	r := mustAppend(t, st, env("p", "after-restart"))
	if r.Seq != 11 {
		t.Fatalf("seq %d", r.Seq)
	}
	if p, _ := st.ReadAfter(bg, 10, 100); p.Truncated || !eq(seqsOf(p), []int64{11}) || p.OldestSeq != 11 {
		t.Fatalf("after new write %+v", p)
	}
}
