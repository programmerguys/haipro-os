// Package events is the Event Mesh's durable event log: one owner-only SQLite
// file (events.db) holding an append-only, globally sequenced event table,
// a corroboration side table, per-consumer ack cursors and retention
// watermarks.
//
// It is storage only. Dedupe windows, sensitivity policy, trust domains and
// HTTP endpoints live in the layers above (Event Mesh Phase 1 PR2/PR3); this
// package gives them the tables and read helpers they need.
//
// The driver is pure Go (modernc.org/sqlite), so the server still builds with
// CGO_ENABLED=0. The phone/desktop daemon (cmd/haipro-connect) must never link
// this package; deps_gate_test.go enforces that.
package events

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite" // Registers the pure-Go "sqlite" driver.
)

// FileName is the database file name inside a state directory.
const FileName = "events.db"

// SchemaVersion is the events.db schema version, stored in PRAGMA user_version.
const SchemaVersion = 1

// BusyTimeout is how long a connection waits on a lock before SQLITE_BUSY.
const BusyTimeout = 5 * time.Second

// readConns bounds the read-only pool. WAL lets these run beside the writer.
const readConns = 4

var (
	// ErrNotFound reports a missing event.
	ErrNotFound = errors.New("EVENT_NOT_FOUND")
	// ErrInvalid reports a malformed argument (empty id, negative seq, bad JSON...).
	ErrInvalid = errors.New("EVENT_INVALID")
	// ErrAckAhead reports an ack for a seq the log has never assigned.
	ErrAckAhead = errors.New("EVENT_ACK_AHEAD")
)

// Store is the event log. All methods are safe for concurrent use.
//
// Writes go through a single connection (SQLite has one writer anyway), so
// in-process writers queue in database/sql instead of racing for the lock and
// surfacing SQLITE_BUSY. Reads use a separate read-only pool and see a
// consistent WAL snapshot per call.
type Store struct {
	path  string
	write *sql.DB
	read  *sql.DB
	now   func() time.Time

	closeOnce sync.Once
	closeErr  error
}

// OpenDir opens (or creates) stateDir/events.db.
func OpenDir(stateDir string) (*Store, error) {
	return Open(filepath.Join(stateDir, FileName))
}

// Open opens (or creates) the event log at path. A missing parent directory is
// created 0700; the database and its WAL/SHM side files are kept at 0600.
func Open(path string) (*Store, error) {
	if path == "" || strings.ContainsAny(path, "?#") {
		return nil, fmt.Errorf("%w: events db path %q", ErrInvalid, path)
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, err
	}
	// Create the file ourselves so SQLite never creates it under a loose umask;
	// SQLite then gives -wal/-shm the same mode as the main file.
	f, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return nil, err
	}
	_ = f.Close()
	if err := enforcePrivate(path); err != nil {
		return nil, err
	}

	// Per-connection pragmas are re-applied by the driver on every new
	// connection, so pool churn can never silently drop them.
	common := "_pragma=busy_timeout(" + fmt.Sprint(BusyTimeout.Milliseconds()) + ")" +
		"&_pragma=foreign_keys(1)" +
		"&_pragma=synchronous(FULL)"
	write, err := sql.Open("sqlite", path+"?_pragma=journal_mode(WAL)&"+common+"&_txlock=immediate")
	if err != nil {
		return nil, err
	}
	write.SetMaxOpenConns(1)
	write.SetMaxIdleConns(1)
	write.SetConnMaxLifetime(0)
	write.SetConnMaxIdleTime(0)

	st := &Store{path: path, write: write, now: time.Now}
	ctx := context.Background()
	if err := st.checkJournal(ctx); err != nil {
		_ = write.Close()
		return nil, err
	}
	if err := st.migrate(ctx); err != nil {
		_ = write.Close()
		return nil, err
	}

	read, err := sql.Open("sqlite", path+"?"+common+"&_pragma=query_only(1)")
	if err != nil {
		_ = write.Close()
		return nil, err
	}
	read.SetMaxOpenConns(readConns)
	read.SetMaxIdleConns(readConns)
	st.read = read

	if err := enforcePrivate(path); err != nil {
		_ = st.Close()
		return nil, err
	}
	return st, nil
}

// Path is the database file path.
func (st *Store) Path() string { return st.path }

// Close checkpoints and closes the database. It is safe to call more than once.
func (st *Store) Close() error {
	st.closeOnce.Do(func() {
		var errs []error
		if st.read != nil {
			errs = append(errs, st.read.Close())
		}
		errs = append(errs, st.write.Close())
		st.closeErr = errors.Join(errs...)
	})
	return st.closeErr
}

// checkJournal confirms the WAL pragma took (it silently stays "delete" on
// filesystems that cannot share memory, which would void our concurrency model).
func (st *Store) checkJournal(ctx context.Context) error {
	var mode string
	if err := st.write.QueryRowContext(ctx, "PRAGMA journal_mode").Scan(&mode); err != nil {
		return err
	}
	if !strings.EqualFold(mode, "wal") {
		return fmt.Errorf("EVENTS_DB_JOURNAL: journal_mode is %q, want wal", mode)
	}
	return nil
}

// enforcePrivate tightens the db and its side files to 0600 and verifies it.
func enforcePrivate(path string) error {
	for _, p := range []string{path, path + "-wal", path + "-shm"} {
		info, err := os.Stat(p)
		if errors.Is(err, os.ErrNotExist) && p != path {
			continue
		}
		if err != nil {
			return err
		}
		if info.Mode().Perm() != 0o600 {
			if err := os.Chmod(p, 0o600); err != nil {
				return err
			}
			if info, err = os.Stat(p); err != nil {
				return err
			}
			if info.Mode().Perm() != 0o600 {
				return fmt.Errorf("EVENTS_DB_PERMISSIONS: %s is %#o, want 0600", p, info.Mode().Perm())
			}
		}
	}
	return nil
}

// schemaV1 is the initial schema. Changes after release go in new versions.
var schemaV1 = []string{
	// events is append-only: rows are inserted, and deleted only as an oldest
	// prefix by Prune. AUTOINCREMENT (not bare rowid) makes seq strictly
	// monotonic forever, even after the table is emptied and reopened.
	`CREATE TABLE events (
		seq              INTEGER PRIMARY KEY AUTOINCREMENT,
		event_id         TEXT    NOT NULL CHECK (event_id <> ''),
		origin_principal TEXT    NOT NULL CHECK (origin_principal <> ''),
		topic            TEXT    NOT NULL CHECK (topic <> ''),
		semantic_key     TEXT    NOT NULL DEFAULT '',
		sensitivity      INTEGER NOT NULL DEFAULT 0 CHECK (sensitivity >= 0),
		ttl_seconds      INTEGER NOT NULL CHECK (ttl_seconds > 0),
		received_at_ms   INTEGER NOT NULL,
		occurred_at_ms   INTEGER,
		payload_json     TEXT    NOT NULL CHECK (json_valid(payload_json)),
		UNIQUE (origin_principal, event_id)
	)`,
	`CREATE INDEX events_semantic_received ON events (semantic_key, received_at_ms)`,
	`CREATE INDEX events_received ON events (received_at_ms)`,
	`CREATE INDEX events_topic_seq ON events (topic, seq)`,
	`CREATE TRIGGER events_append_only BEFORE UPDATE ON events
	 BEGIN SELECT RAISE(ABORT, 'EVENTS_APPEND_ONLY'); END`,

	// Corroborations hang off an event instead of mutating it.
	`CREATE TABLE event_corroborations (
		event_seq          INTEGER NOT NULL REFERENCES events (seq) ON DELETE CASCADE,
		origin_principal   TEXT    NOT NULL CHECK (origin_principal <> ''),
		event_id           TEXT    NOT NULL CHECK (event_id <> ''),
		corroborated_at_ms INTEGER NOT NULL,
		detail_json        TEXT    CHECK (detail_json IS NULL OR json_valid(detail_json)),
		UNIQUE (event_seq, origin_principal, event_id)
	)`,

	`CREATE TABLE consumers (
		consumer_id    TEXT    PRIMARY KEY CHECK (consumer_id <> ''),
		last_acked_seq INTEGER NOT NULL CHECK (last_acked_seq >= 0),
		updated_at_ms  INTEGER NOT NULL
	)`,

	// store_meta holds watermarks updated in the same transaction as the rows
	// they describe: latest_seq (highest seq ever assigned) and
	// pruned_through_seq (every seq <= it has been deleted).
	`CREATE TABLE store_meta (
		key   TEXT    PRIMARY KEY,
		value INTEGER NOT NULL
	)`,
	`INSERT INTO store_meta (key, value) VALUES ('latest_seq', 0), ('pruned_through_seq', 0)`,
}

// migrate brings the schema to SchemaVersion inside one transaction.
func (st *Store) migrate(ctx context.Context) error {
	tx, err := st.write.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var version int
	if err := tx.QueryRowContext(ctx, "PRAGMA user_version").Scan(&version); err != nil {
		return err
	}
	switch {
	case version == SchemaVersion:
		return tx.Commit()
	case version > SchemaVersion:
		return fmt.Errorf("EVENTS_DB_VERSION: schema %d is newer than %d", version, SchemaVersion)
	case version != 0:
		return fmt.Errorf("EVENTS_DB_VERSION: no migration from schema %d", version)
	}
	for _, stmt := range schemaV1 {
		if _, err := tx.ExecContext(ctx, stmt); err != nil {
			return fmt.Errorf("EVENTS_DB_SCHEMA: %w", err)
		}
	}
	if _, err := tx.ExecContext(ctx, fmt.Sprintf("PRAGMA user_version = %d", SchemaVersion)); err != nil {
		return err
	}
	return tx.Commit()
}

// queryer is the read surface shared by *sql.DB and *sql.Tx.
type queryer interface {
	QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row
	QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error)
}

func metaValue(ctx context.Context, q queryer, key string) (int64, error) {
	var v int64
	err := q.QueryRowContext(ctx, `SELECT value FROM store_meta WHERE key = ?`, key).Scan(&v)
	return v, err
}

func (st *Store) nowMs() int64 { return st.now().UnixMilli() }
