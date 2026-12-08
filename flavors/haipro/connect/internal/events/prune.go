package events

import (
	"context"
	"fmt"
	"time"
)

// PrunePolicy selects the oldest events to delete. MaxAge and MaxEvents may be
// used alone or together (whichever removes more wins); at least one is required.
type PrunePolicy struct {
	// MaxAge removes events received more than MaxAge before Now.
	MaxAge time.Duration
	// MaxEvents keeps at most this many of the newest events.
	MaxEvents int
	// Now is the reference time for MaxAge; zero means the store clock.
	Now time.Time
}

// PruneResult reports what one Prune removed.
type PruneResult struct {
	DeletedEvents         int64
	DeletedCorroborations int64
	// PrunedThroughSeq is the watermark after the prune.
	PrunedThroughSeq int64
}

// Prune deletes the oldest events allowed by p, cascading to their
// corroborations, and advances pruned_through_seq, all in one transaction.
//
// Deletion is always a seq prefix, so "every seq <= PrunedThroughSeq is gone,
// everything above is present" holds and ReadAfter can report gaps exactly.
// For MaxAge the prefix stops at the first event still inside the window: if
// the server clock ever stepped back, a younger event keeps the older ones
// behind it rather than punching a hole in the middle of the log.
// Consumer cursors do not hold back retention; lagging consumers see
// Truncated on their next read.
func (st *Store) Prune(ctx context.Context, p PrunePolicy) (PruneResult, error) {
	if p.MaxAge < 0 || p.MaxEvents < 0 || (p.MaxAge == 0 && p.MaxEvents == 0) {
		return PruneResult{}, fmt.Errorf("%w: prune needs MaxAge > 0 and/or MaxEvents > 0", ErrInvalid)
	}
	now := p.Now
	if now.IsZero() {
		now = st.now()
	}
	tx, err := st.write.BeginTx(ctx, nil)
	if err != nil {
		return PruneResult{}, err
	}
	defer tx.Rollback()

	pruned, err := metaValue(ctx, tx, "pruned_through_seq")
	if err != nil {
		return PruneResult{}, err
	}
	cutoff := pruned
	if p.MaxAge > 0 {
		threshold := now.Add(-p.MaxAge).UnixMilli()
		var c int64
		// Everything below the first in-window event; all rows if none is in window.
		if err := tx.QueryRowContext(ctx, `SELECT coalesce(
				(SELECT min(seq) FROM events WHERE received_at_ms >= ?) - 1,
				(SELECT max(seq) FROM events),
				0)`, threshold).Scan(&c); err != nil {
			return PruneResult{}, err
		}
		cutoff = max(cutoff, c)
	}
	if p.MaxEvents > 0 {
		var c int64
		if err := tx.QueryRowContext(ctx, `SELECT coalesce(
				(SELECT seq FROM events ORDER BY seq DESC LIMIT 1 OFFSET ?), 0)`,
			p.MaxEvents).Scan(&c); err != nil {
			return PruneResult{}, err
		}
		cutoff = max(cutoff, c)
	}
	res := PruneResult{PrunedThroughSeq: pruned}
	if cutoff <= pruned {
		return res, tx.Commit()
	}

	if err := tx.QueryRowContext(ctx,
		`SELECT count(*) FROM event_corroborations WHERE event_seq <= ?`, cutoff).Scan(&res.DeletedCorroborations); err != nil {
		return PruneResult{}, err
	}
	r, err := tx.ExecContext(ctx, `DELETE FROM events WHERE seq <= ?`, cutoff)
	if err != nil {
		return PruneResult{}, err
	}
	if res.DeletedEvents, err = r.RowsAffected(); err != nil {
		return PruneResult{}, err
	}
	if _, err := tx.ExecContext(ctx,
		`UPDATE store_meta SET value = ? WHERE key = 'pruned_through_seq'`, cutoff); err != nil {
		return PruneResult{}, err
	}
	res.PrunedThroughSeq = cutoff
	return res, tx.Commit()
}
