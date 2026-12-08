package events

import (
	"context"
	"fmt"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// TestConcurrentAppendReadAckPrune hammers one Store from many goroutines.
// Run under -race. Any error (including SQLITE_BUSY) fails the test, and every
// reader must observe strictly increasing seqs with no event served twice.
func TestConcurrentAppendReadAckPrune(t *testing.T) {
	st, _ := openTemp(t)
	st.now = time.Now
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	const (
		writers         = 8
		eventsPerWriter = 150
		readers         = 4
		ackers          = 3
	)
	var (
		wg      sync.WaitGroup
		errs    = make(chan error, 64)
		written atomic.Int64
		done    = make(chan struct{})
	)
	fail := func(err error) {
		select {
		case errs <- err:
		default:
		}
	}

	for w := 0; w < writers; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; i < eventsPerWriter; i++ {
				e := env(fmt.Sprintf("machine:%d", w), fmt.Sprintf("e%d", i))
				res, err := st.Append(ctx, e)
				if err != nil {
					fail(fmt.Errorf("append: %w", err))
					return
				}
				if res.Duplicate {
					fail(fmt.Errorf("unexpected duplicate %+v", res))
					return
				}
				written.Add(1)
				// Redeliver every 10th event: must dedupe to the same seq.
				if i%10 == 0 {
					again, err := st.Append(ctx, e)
					if err != nil || !again.Duplicate || again.Seq != res.Seq {
						fail(fmt.Errorf("redelivery %+v %v, want seq %d", again, err, res.Seq))
						return
					}
				}
			}
		}(w)
	}

	// All racers append the same (principal, id): exactly one wins a seq.
	var raceSeqs sync.Map
	var fresh atomic.Int32
	for r := 0; r < 8; r++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			res, err := st.Append(ctx, env("machine:race", "same-id"))
			if err != nil {
				fail(err)
				return
			}
			if !res.Duplicate {
				fresh.Add(1)
			}
			raceSeqs.Store(res.Seq, true)
		}()
	}

	var rwg sync.WaitGroup
	for r := 0; r < readers; r++ {
		rwg.Add(1)
		go func(r int) {
			defer rwg.Done()
			var after int64
			seen := map[int64]bool{}
			for {
				p, err := st.ReadAfter(ctx, after, 37)
				if err != nil {
					fail(fmt.Errorf("read: %w", err))
					return
				}
				for _, ev := range p.Events {
					if ev.Seq <= after || seen[ev.Seq] {
						fail(fmt.Errorf("reader %d: seq %d after %d (seen=%v)", r, ev.Seq, after, seen[ev.Seq]))
						return
					}
					seen[ev.Seq] = true
					after = ev.Seq
				}
				if p.NextSeq < after {
					fail(fmt.Errorf("reader %d: NextSeq %d regressed below %d", r, p.NextSeq, after))
					return
				}
				after = p.NextSeq
				select {
				case <-done:
					if !p.More {
						return
					}
				default:
				}
			}
		}(r)
	}

	for a := 0; a < ackers; a++ {
		rwg.Add(1)
		go func(a int) {
			defer rwg.Done()
			id := fmt.Sprintf("consumer:%d", a)
			var high int64
			for i := 0; ; i++ {
				w, err := st.Watermarks(ctx)
				if err != nil {
					fail(err)
					return
				}
				target := w.LatestSeq
				if i%3 == 0 {
					target /= 2 // Stale acks interleaved with fresh ones.
				}
				cur, err := st.AckConsumer(ctx, id, target)
				if err != nil {
					fail(fmt.Errorf("ack: %w", err))
					return
				}
				if cur.LastAckedSeq < high {
					fail(fmt.Errorf("%s cursor regressed %d -> %d", id, high, cur.LastAckedSeq))
					return
				}
				high = cur.LastAckedSeq
				select {
				case <-done:
					return
				default:
				}
			}
		}(a)
	}

	rwg.Add(1)
	go func() {
		defer rwg.Done()
		var last int64
		for {
			res, err := st.Prune(ctx, PrunePolicy{MaxEvents: 200})
			if err != nil {
				fail(fmt.Errorf("prune: %w", err))
				return
			}
			if res.PrunedThroughSeq < last {
				fail(fmt.Errorf("pruned_through regressed %d -> %d", last, res.PrunedThroughSeq))
				return
			}
			last = res.PrunedThroughSeq
			select {
			case <-done:
				return
			case <-time.After(2 * time.Millisecond):
			}
		}
	}()

	wg.Wait()
	close(done)
	rwg.Wait()
	close(errs)
	for err := range errs {
		t.Error(err)
	}
	if t.Failed() {
		return
	}

	if fresh.Load() != 1 {
		t.Fatalf("%d racers got a fresh seq for one event id", fresh.Load())
	}
	n := 0
	raceSeqs.Range(func(_, _ any) bool { n++; return true })
	if n != 1 {
		t.Fatalf("racers saw %d different seqs", n)
	}
	w, err := st.Watermarks(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if want := written.Load() + 1; w.LatestSeq != want {
		t.Fatalf("latest %d, want %d (no gaps from duplicates)", w.LatestSeq, want)
	}
	var rows int64
	st.read.QueryRowContext(ctx, `SELECT count(*) FROM events`).Scan(&rows)
	if rows != w.LatestSeq-w.PrunedThroughSeq {
		t.Fatalf("rows %d != latest %d - pruned %d: the log is not a contiguous suffix", rows, w.LatestSeq, w.PrunedThroughSeq)
	}
}
