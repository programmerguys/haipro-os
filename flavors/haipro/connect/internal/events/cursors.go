package events

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
)

// Cursor is a consumer's durable position: everything at or below
// LastAckedSeq has been processed.
type Cursor struct {
	ConsumerID   string
	LastAckedSeq int64
	UpdatedAtMs  int64
}

// GetConsumerCursor returns consumerID's cursor; found is false for a consumer
// that has never acked.
func (st *Store) GetConsumerCursor(ctx context.Context, consumerID string) (c Cursor, found bool, err error) {
	if err := validID("consumerId", consumerID); err != nil {
		return Cursor{}, false, err
	}
	c.ConsumerID = consumerID
	err = st.read.QueryRowContext(ctx,
		`SELECT last_acked_seq, updated_at_ms FROM consumers WHERE consumer_id = ?`,
		consumerID).Scan(&c.LastAckedSeq, &c.UpdatedAtMs)
	if errors.Is(err, sql.ErrNoRows) {
		return c, false, nil
	}
	if err != nil {
		return Cursor{}, false, err
	}
	return c, true, nil
}

// AckConsumer records that consumerID processed everything through seq and
// returns the resulting cursor. Cursors never move backwards: a late, smaller
// ack only refreshes UpdatedAtMs. Acking a seq the log never assigned fails
// with ErrAckAhead, so a confused client cannot skip future events.
func (st *Store) AckConsumer(ctx context.Context, consumerID string, seq int64) (Cursor, error) {
	if err := validID("consumerId", consumerID); err != nil {
		return Cursor{}, err
	}
	if seq < 0 {
		return Cursor{}, fmt.Errorf("%w: negative seq", ErrInvalid)
	}
	tx, err := st.write.BeginTx(ctx, nil)
	if err != nil {
		return Cursor{}, err
	}
	defer tx.Rollback()
	latest, err := metaValue(ctx, tx, "latest_seq")
	if err != nil {
		return Cursor{}, err
	}
	if seq > latest {
		return Cursor{}, fmt.Errorf("%w: seq %d > latest %d", ErrAckAhead, seq, latest)
	}
	c := Cursor{ConsumerID: consumerID}
	err = tx.QueryRowContext(ctx, `INSERT INTO consumers (consumer_id, last_acked_seq, updated_at_ms)
		VALUES (?, ?, ?)
		ON CONFLICT (consumer_id) DO UPDATE SET
			last_acked_seq = max(consumers.last_acked_seq, excluded.last_acked_seq),
			updated_at_ms  = excluded.updated_at_ms
		RETURNING last_acked_seq, updated_at_ms`,
		consumerID, seq, st.nowMs()).Scan(&c.LastAckedSeq, &c.UpdatedAtMs)
	if err != nil {
		return Cursor{}, err
	}
	return c, tx.Commit()
}
