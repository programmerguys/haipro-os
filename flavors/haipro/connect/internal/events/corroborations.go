package events

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
)

// Corroboration records that another principal reported the same happening
// as an already stored event, without mutating the event row.
type Corroboration struct {
	EventSeq         int64
	OriginPrincipal  string
	EventID          string
	CorroboratedAtMs int64
	// Detail is optional JSON metadata (e.g. a digest of the corroborating envelope).
	Detail json.RawMessage
}

// AddCorroboration attaches c to event c.EventSeq. CorroboratedAtMs 0 means
// now. Re-adding the same (EventSeq, OriginPrincipal, EventID) is a no-op and
// reports added=false. A missing event is ErrNotFound.
func (st *Store) AddCorroboration(ctx context.Context, c Corroboration) (added bool, err error) {
	if c.EventSeq <= 0 {
		return false, fmt.Errorf("%w: eventSeq must be > 0", ErrInvalid)
	}
	if err := validID("originPrincipal", c.OriginPrincipal); err != nil {
		return false, err
	}
	if err := validID("eventId", c.EventID); err != nil {
		return false, err
	}
	var detail any
	if len(c.Detail) > 0 {
		if !json.Valid(c.Detail) {
			return false, fmt.Errorf("%w: detail is not JSON", ErrInvalid)
		}
		detail = string(c.Detail)
	}
	if c.CorroboratedAtMs <= 0 {
		c.CorroboratedAtMs = st.nowMs()
	}
	tx, err := st.write.BeginTx(ctx, nil)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	var one int
	if err := tx.QueryRowContext(ctx, `SELECT 1 FROM events WHERE seq = ?`, c.EventSeq).Scan(&one); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return false, ErrNotFound
		}
		return false, err
	}
	r, err := tx.ExecContext(ctx, `INSERT INTO event_corroborations
		(event_seq, origin_principal, event_id, corroborated_at_ms, detail_json)
		VALUES (?, ?, ?, ?, ?)
		ON CONFLICT (event_seq, origin_principal, event_id) DO NOTHING`,
		c.EventSeq, c.OriginPrincipal, c.EventID, c.CorroboratedAtMs, detail)
	if err != nil {
		return false, err
	}
	n, err := r.RowsAffected()
	if err != nil {
		return false, err
	}
	return n == 1, tx.Commit()
}

// ListCorroborations returns eventSeq's corroborations, oldest first.
func (st *Store) ListCorroborations(ctx context.Context, eventSeq int64) ([]Corroboration, error) {
	rows, err := st.read.QueryContext(ctx, `SELECT event_seq, origin_principal, event_id,
		corroborated_at_ms, detail_json FROM event_corroborations
		WHERE event_seq = ? ORDER BY corroborated_at_ms, rowid`, eventSeq)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Corroboration
	for rows.Next() {
		var c Corroboration
		var detail sql.NullString
		if err := rows.Scan(&c.EventSeq, &c.OriginPrincipal, &c.EventID, &c.CorroboratedAtMs, &detail); err != nil {
			return nil, err
		}
		if detail.Valid {
			c.Detail = json.RawMessage(detail.String)
		}
		out = append(out, c)
	}
	return out, rows.Err()
}
