package events

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
)

// DefaultTTLSeconds is the TTL applied when an envelope carries none (D6).
// Expiry is always measured from the server's ReceivedAtMs, never the
// producer's clock.
const DefaultTTLSeconds = 900

// MaxIDLength bounds event ids, principals, topics and semantic keys.
const MaxIDLength = 512

// DefaultReadLimit and MaxReadLimit bound ReadAfter pages.
const (
	DefaultReadLimit = 100
	MaxReadLimit     = 1000
)

// Envelope is one Mesh event as a producer sent it. The whole envelope is
// stored verbatim (payload_json); the indexed columns are projections of it.
type Envelope struct {
	// EventID is unique per OriginPrincipal; together they are the idempotency key.
	EventID string `json:"eventId"`
	// OriginPrincipal is the authenticated sender. Callers set it from the
	// verified session, never from client-supplied JSON.
	OriginPrincipal string `json:"originPrincipal"`
	Topic           string `json:"topic"`
	// SemanticKey is "<domain>:<stable-id>", chosen by the producer (D4).
	SemanticKey string `json:"semanticKey,omitempty"`
	// Sensitivity is an ordinal: higher is more sensitive. 0 is the least.
	Sensitivity int `json:"sensitivity"`
	// TTLSeconds counts from ReceivedAtMs; 0 means DefaultTTLSeconds.
	TTLSeconds int `json:"ttlSeconds,omitempty"`
	// OccurredAtMs is the producer's own clock, informational only.
	OccurredAtMs int64           `json:"occurredAtMs,omitempty"`
	Payload      json.RawMessage `json:"payload,omitempty"`
	// Sig is reserved for a producer signature (D1); Phase 1 does not verify it.
	Sig string `json:"sig,omitempty"`
}

// Event is a stored envelope with its server-assigned position and time.
type Event struct {
	Seq          int64    `json:"seq"`
	ReceivedAtMs int64    `json:"receivedAtMs"`
	Envelope     Envelope `json:"envelope"`
}

// AppendResult reports where an envelope landed.
type AppendResult struct {
	Seq          int64
	ReceivedAtMs int64
	// Duplicate means (OriginPrincipal, EventID) was already stored; Seq and
	// ReceivedAtMs are the original row's and nothing was written.
	Duplicate bool
}

func validID(field, v string) error {
	if v == "" || len(v) > MaxIDLength {
		return fmt.Errorf("%w: %s must be 1..%d bytes", ErrInvalid, field, MaxIDLength)
	}
	return nil
}

func (e *Envelope) normalize() error {
	if err := validID("eventId", e.EventID); err != nil {
		return err
	}
	if err := validID("originPrincipal", e.OriginPrincipal); err != nil {
		return err
	}
	if err := validID("topic", e.Topic); err != nil {
		return err
	}
	if len(e.SemanticKey) > MaxIDLength {
		return fmt.Errorf("%w: semanticKey longer than %d bytes", ErrInvalid, MaxIDLength)
	}
	if e.Sensitivity < 0 || e.TTLSeconds < 0 || e.OccurredAtMs < 0 {
		return fmt.Errorf("%w: sensitivity, ttlSeconds and occurredAtMs must be >= 0", ErrInvalid)
	}
	if len(e.Payload) > 0 && !json.Valid(e.Payload) {
		return fmt.Errorf("%w: payload is not JSON", ErrInvalid)
	}
	if e.TTLSeconds == 0 {
		e.TTLSeconds = DefaultTTLSeconds
	}
	return nil
}

// Append stores env with a new seq, or returns the existing row when
// (OriginPrincipal, EventID) is already present. ReceivedAtMs is the server
// clock at append time.
func (st *Store) Append(ctx context.Context, env Envelope) (AppendResult, error) {
	if err := env.normalize(); err != nil {
		return AppendResult{}, err
	}
	payload, err := json.Marshal(env)
	if err != nil {
		return AppendResult{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	tx, err := st.write.BeginTx(ctx, nil)
	if err != nil {
		return AppendResult{}, err
	}
	defer tx.Rollback()

	var res AppendResult
	err = tx.QueryRowContext(ctx,
		`SELECT seq, received_at_ms FROM events WHERE origin_principal = ? AND event_id = ?`,
		env.OriginPrincipal, env.EventID).Scan(&res.Seq, &res.ReceivedAtMs)
	switch {
	case err == nil:
		res.Duplicate = true
		return res, tx.Commit()
	case !errors.Is(err, sql.ErrNoRows):
		return AppendResult{}, err
	}

	res.ReceivedAtMs = st.nowMs()
	var occurred any
	if env.OccurredAtMs > 0 {
		occurred = env.OccurredAtMs
	}
	r, err := tx.ExecContext(ctx, `INSERT INTO events
		(event_id, origin_principal, topic, semantic_key, sensitivity, ttl_seconds,
		 received_at_ms, occurred_at_ms, payload_json)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
		env.EventID, env.OriginPrincipal, env.Topic, env.SemanticKey, env.Sensitivity,
		env.TTLSeconds, res.ReceivedAtMs, occurred, string(payload))
	if err != nil {
		return AppendResult{}, err
	}
	if res.Seq, err = r.LastInsertId(); err != nil {
		return AppendResult{}, err
	}
	if _, err := tx.ExecContext(ctx,
		`UPDATE store_meta SET value = max(value, ?) WHERE key = 'latest_seq'`, res.Seq); err != nil {
		return AppendResult{}, err
	}
	return res, tx.Commit()
}

const eventColumns = `seq, received_at_ms, payload_json`

func scanEvent(scan func(...any) error) (Event, error) {
	var ev Event
	var payload string
	if err := scan(&ev.Seq, &ev.ReceivedAtMs, &payload); err != nil {
		return Event{}, err
	}
	if err := json.Unmarshal([]byte(payload), &ev.Envelope); err != nil {
		return Event{}, fmt.Errorf("EVENTS_DB_CORRUPT: seq %d: %w", ev.Seq, err)
	}
	return ev, nil
}

// Get returns the event at seq.
func (st *Store) Get(ctx context.Context, seq int64) (Event, error) {
	ev, err := scanEvent(st.read.QueryRowContext(ctx,
		`SELECT `+eventColumns+` FROM events WHERE seq = ?`, seq).Scan)
	if errors.Is(err, sql.ErrNoRows) {
		return Event{}, ErrNotFound
	}
	return ev, err
}

// FindLatestBySemanticKey returns the newest event (by ReceivedAtMs, then seq)
// with semanticKey received at or after sinceReceivedAtMs. It is the lookup a
// dedupe window needs; it applies no policy itself.
func (st *Store) FindLatestBySemanticKey(ctx context.Context, semanticKey string, sinceReceivedAtMs int64) (Event, bool, error) {
	if semanticKey == "" {
		return Event{}, false, fmt.Errorf("%w: empty semanticKey", ErrInvalid)
	}
	ev, err := scanEvent(st.read.QueryRowContext(ctx, `SELECT `+eventColumns+` FROM events
		WHERE semantic_key = ? AND received_at_ms >= ?
		ORDER BY received_at_ms DESC, seq DESC LIMIT 1`, semanticKey, sinceReceivedAtMs).Scan)
	if errors.Is(err, sql.ErrNoRows) {
		return Event{}, false, nil
	}
	if err != nil {
		return Event{}, false, err
	}
	return ev, true, nil
}

// Watermarks describe the log's extent.
type Watermarks struct {
	// LatestSeq is the highest seq ever assigned. It never decreases, even
	// when every row has been pruned.
	LatestSeq int64
	// OldestSeq is the smallest seq still stored, or 0 when the log is empty.
	OldestSeq int64
	// PrunedThroughSeq is the highest seq removed by Prune: every seq at or
	// below it is gone, every seq above it up to LatestSeq is present.
	PrunedThroughSeq int64
}

func watermarks(ctx context.Context, q queryer) (Watermarks, error) {
	var w Watermarks
	var err error
	if w.LatestSeq, err = metaValue(ctx, q, "latest_seq"); err != nil {
		return w, err
	}
	if w.PrunedThroughSeq, err = metaValue(ctx, q, "pruned_through_seq"); err != nil {
		return w, err
	}
	err = q.QueryRowContext(ctx, `SELECT coalesce(min(seq), 0) FROM events`).Scan(&w.OldestSeq)
	return w, err
}

// Watermarks returns the log's current extent.
func (st *Store) Watermarks(ctx context.Context) (Watermarks, error) {
	tx, err := st.read.BeginTx(ctx, nil)
	if err != nil {
		return Watermarks{}, err
	}
	defer tx.Rollback()
	return watermarks(ctx, tx)
}

// Page is one ReadAfter result.
type Page struct {
	Events []Event
	// NextSeq is the cursor for the next call: the last returned seq, or, when
	// nothing was returned, the caller's afterSeq raised past any pruned gap.
	NextSeq int64
	Watermarks
	// Truncated means events after afterSeq were pruned before this read:
	// the consumer missed them and must resync from a snapshot.
	Truncated bool
	// More means events beyond NextSeq are already available.
	More bool
}

// ReadAfter returns up to limit events with seq > afterSeq, oldest first,
// from one consistent snapshot. limit <= 0 means DefaultReadLimit; it is
// capped at MaxReadLimit.
func (st *Store) ReadAfter(ctx context.Context, afterSeq int64, limit int) (Page, error) {
	if afterSeq < 0 {
		return Page{}, fmt.Errorf("%w: negative afterSeq", ErrInvalid)
	}
	if limit <= 0 {
		limit = DefaultReadLimit
	}
	if limit > MaxReadLimit {
		limit = MaxReadLimit
	}
	tx, err := st.read.BeginTx(ctx, nil)
	if err != nil {
		return Page{}, err
	}
	defer tx.Rollback()

	w, err := watermarks(ctx, tx)
	if err != nil {
		return Page{}, err
	}
	p := Page{Watermarks: w, Truncated: afterSeq < w.PrunedThroughSeq, NextSeq: max(afterSeq, w.PrunedThroughSeq)}
	rows, err := tx.QueryContext(ctx, `SELECT `+eventColumns+` FROM events
		WHERE seq > ? ORDER BY seq LIMIT ?`, afterSeq, limit)
	if err != nil {
		return Page{}, err
	}
	defer rows.Close()
	for rows.Next() {
		ev, err := scanEvent(rows.Scan)
		if err != nil {
			return Page{}, err
		}
		p.Events = append(p.Events, ev)
		p.NextSeq = ev.Seq
	}
	if err := rows.Err(); err != nil {
		return Page{}, err
	}
	p.More = p.NextSeq < w.LatestSeq
	return p, nil
}
