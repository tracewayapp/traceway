//go:build telemetry_duckdb

package retention

import (
	"context"
	"database/sql"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/memlimit"
	"github.com/tracewayapp/traceway/backend/v2/app/migrations"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

func openDuckDBLikeTheServer(t *testing.T) (telemetryPath string) {
	t.Helper()
	return openDuckDBWithLimit(t, "1GB")
}

func openDuckDBWithLimit(t *testing.T, memoryLimit string) (telemetryPath string) {
	t.Helper()
	dir := t.TempDir()
	wasDuckDB := db.IsDuckDBTelemetry()
	prevConfig, prevDB, prevTelDB, prevDriver, prevConnector := config.Config, db.DB, db.TelemetryDB, db.Driver, db.DuckDBConnector
	restoreBudget := db.HoldIndexBudget()
	config.Config = &config.Cfg{DBType: "sqlite", SQLitePath: filepath.Join(dir, "traceway.db"), DuckDBMemoryLimit: memoryLimit}
	if err := db.Init(); err != nil {
		t.Fatalf("db.Init: %v", err)
	}
	mainDB, telDB := db.DB, db.TelemetryDB
	t.Cleanup(func() {
		telDB.Close()
		mainDB.Close()
		db.SetDuckDBTelemetry(wasDuckDB)
		config.Config, db.DB, db.TelemetryDB, db.Driver, db.DuckDBConnector = prevConfig, prevDB, prevTelDB, prevDriver, prevConnector
		restoreBudget()
	})
	models.Init(db.Driver)
	if err := migrations.Run("sqlite"); err != nil {
		t.Fatalf("migrations: %v", err)
	}
	return filepath.Join(dir, "traceway_telemetry.duckdb")
}

// storeSpans writes rows with a payload that does not compress, like the OTLP blobs.
func storeSpans(t *testing.T, rows, ageDays int) {
	t.Helper()
	if _, err := db.TelemetryDB.Exec(`INSERT INTO spans_v2 (project_id, trace_id, span_id, recorded_at, trace_key, otlp)
		SELECT 'p', uuid()::VARCHAR, i::VARCHAR, ?, 'p:' || uuid()::VARCHAR,
			(uuid()::VARCHAR || uuid()::VARCHAR || uuid()::VARCHAR || uuid()::VARCHAR || uuid()::VARCHAR || uuid()::VARCHAR)::BLOB
		FROM range(?) r(i)`, time.Now().UTC().AddDate(0, 0, -ageDays), rows); err != nil {
		t.Fatalf("insert spans: %v", err)
	}
}

func queryInt(t *testing.T, query string) int64 {
	t.Helper()
	var n int64
	if err := db.TelemetryDB.QueryRow(query).Scan(&n); err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	return n
}

func usedBlocks(t *testing.T) int64 {
	return queryInt(t, "SELECT used_blocks FROM pragma_database_size()")
}

// spanDataBlocks leaves out the index, whose size also changes when it is rebuilt.
func spanDataBlocks(t *testing.T) int64 {
	return queryInt(t, `SELECT COUNT(DISTINCT block) FROM (
		SELECT block_id AS block FROM pragma_storage_info('spans_v2') WHERE persistent AND block_id >= 0
		UNION ALL
		SELECT unnest(additional_block_ids) FROM pragma_storage_info('spans_v2') WHERE persistent)`)
}

func spanCount(t *testing.T) int64 {
	return queryInt(t, "SELECT COUNT(*) FROM spans_v2")
}

func assertSpansIndex(t *testing.T) {
	t.Helper()
	if n := queryInt(t, "SELECT COUNT(*) FROM duckdb_indexes() WHERE index_name = 'idx_spans_v2_trace_key'"); n != 1 {
		t.Errorf("found %d trace_key indexes, want 1", n)
	}
}

func spansIndexOID(t *testing.T) int64 {
	t.Helper()
	return queryInt(t, "SELECT index_oid FROM duckdb_indexes() WHERE index_name = 'idx_spans_v2_trace_key'")
}

func checkpointDuckDB(t *testing.T) {
	t.Helper()
	if _, err := db.TelemetryDB.Exec("FORCE CHECKPOINT"); err != nil {
		t.Fatalf("checkpoint: %v", err)
	}
}

func TestDuckDBRetention_FreesExpiredSpans(t *testing.T) {
	path := openDuckDBLikeTheServer(t)
	for range 4 {
		storeSpans(t, 2*duckDBRowGroupRows, 2)
	}
	storeSpans(t, 1000, 0)
	checkpointDuckDB(t)
	blocks := usedBlocks(t)
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}

	runSQLiteRetention(context.Background(), 1)

	if n := spanCount(t); n != 1000 {
		t.Errorf("%d spans left, want 1000", n)
	}
	if after := usedBlocks(t); after > blocks/10 {
		t.Errorf("used blocks went from %d to %d, want the expired spans' blocks free", blocks, after)
	}
	after, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("used blocks %d -> %d, file %d -> %d MB", blocks, usedBlocks(t), before.Size()>>20, after.Size()>>20)
	if after.Size() >= before.Size() {
		t.Errorf("file went from %d to %d bytes, want it smaller", before.Size(), after.Size())
	}
	assertSpansIndex(t)
}

func TestDuckDBRetention_FileStopsGrowing(t *testing.T) {
	path := openDuckDBLikeTheServer(t)
	size := func() int64 {
		info, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		return info.Size()
	}
	var first int64
	for round := range 5 {
		storeSpans(t, 2*duckDBRowGroupRows, 2)
		checkpointDuckDB(t)
		if round == 0 {
			first = size()
		}
		runSQLiteRetention(context.Background(), 1)
	}
	storeSpans(t, 2*duckDBRowGroupRows, 0)
	checkpointDuckDB(t)
	t.Logf("file after one load: %d MB, after six loads with retention: %d MB", first>>20, size()>>20)
	if last := size(); last > 2*first {
		t.Errorf("file grew from %d to %d bytes while the stored spans stayed the same", first, last)
	}
}

func TestDuckDBRetention_ReclaimsRowsOldVersionsLeftDead(t *testing.T) {
	openDuckDBLikeTheServer(t)
	storeSpans(t, 3*duckDBRowGroupRows, 2)
	storeSpans(t, 1000, 0)
	checkpointDuckDB(t)
	if _, err := db.TelemetryDB.Exec("DELETE FROM spans_v2 WHERE recorded_at < now()::TIMESTAMP - INTERVAL 1 DAY"); err != nil {
		t.Fatal(err)
	}
	checkpointDuckDB(t)
	blocks := usedBlocks(t)

	runSQLiteRetention(context.Background(), 1)

	if after := usedBlocks(t); after > blocks/10 {
		t.Errorf("used blocks went from %d to %d with nothing left to expire, want the dead rows gone", blocks, after)
	}
	if n := spanCount(t); n != 1000 {
		t.Errorf("%d spans left, want 1000", n)
	}
}

func TestDuckDBRetention_ScatteredDeletionsDoNotRebuildAnIdleIndex(t *testing.T) {
	openDuckDBLikeTheServer(t)
	// With every fifth row expired, no two adjacent groups fit into one.
	const rows = 8 * duckDBRowGroupRows
	if _, err := db.TelemetryDB.Exec(`INSERT INTO spans_v2 (project_id, trace_id, span_id, recorded_at, trace_key)
		SELECT 'p', i::VARCHAR, i::VARCHAR, IF(i % 5 = 0, now() - INTERVAL 2 DAY, now()), 'p:' || i::VARCHAR
		FROM range(?) r(i)`, rows); err != nil {
		t.Fatal(err)
	}
	checkpointDuckDB(t)
	initialIndex := spansIndexOID(t)
	runSQLiteRetention(t.Context(), 1)
	oid := spansIndexOID(t)
	if oid == initialIndex || spanCount(t) != rows*4/5 {
		t.Fatal("first pass did not compact and delete the expired spans")
	}
	for _, expired := range []int{0, 10} {
		if expired > 0 {
			storeSpans(t, expired, 2)
		}
		runSQLiteRetention(t.Context(), 1)
		if n := spanCount(t); n != rows*4/5 {
			t.Errorf("%d live spans, want %d", n, rows*4/5)
		}
		if spansIndexOID(t) != oid {
			t.Errorf("rebuilt the index again for %d new expired rows", expired)
		}
	}
	// Once another full group expires the worker must try again.
	storeSpans(t, duckDBRowGroupRows, 2)
	runSQLiteRetention(t.Context(), 1)
	if spansIndexOID(t) == oid || spanCount(t) != rows*4/5 {
		t.Error("did not retry compaction after a row group expired")
	}
}

func TestDuckDBRetention_FreesASmallShareOfTheTable(t *testing.T) {
	openDuckDBLikeTheServer(t)
	storeSpans(t, duckDBRowGroupRows, 2)
	for range 3 {
		storeSpans(t, 10*duckDBRowGroupRows, 0)
	}
	checkpointDuckDB(t)
	blocks := spanDataBlocks(t)

	runSQLiteRetention(context.Background(), 1)

	if n := spanCount(t); n != 30*duckDBRowGroupRows {
		t.Errorf("%d spans left, want %d", n, 30*duckDBRowGroupRows)
	}
	after := spanDataBlocks(t)
	t.Logf("span data blocks %d -> %d", blocks, after)
	if after >= blocks-blocks/50 {
		t.Errorf("span data blocks went from %d to %d, want the 3%% that expired free", blocks, after)
	}
	assertSpansIndex(t)
}

func TestDuckDBRetention_FileShrinksAfterAFlood(t *testing.T) {
	path := openDuckDBLikeTheServer(t)
	size := func() int64 {
		info, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		return info.Size()
	}
	checkpointDuckDB(t)
	for range 5 {
		storeSpans(t, 2*duckDBRowGroupRows, 45)
	}
	storeSpans(t, 2*duckDBRowGroupRows, 20)
	checkpointDuckDB(t)
	full := size()
	fullBlocks := usedBlocks(t)
	runSQLiteRetention(context.Background(), 30)
	// Metadata only moves in a checkpoint that has something to write.
	storeSpans(t, 100, 0)
	runSQLiteRetention(context.Background(), 30)
	first := size()
	storeSpans(t, duckDBRowGroupRows, 5)
	checkpointDuckDB(t)
	runSQLiteRetention(context.Background(), 10)
	// These go into the free space in front of the spans that are 5 days old.
	storeSpans(t, duckDBRowGroupRows, 0)
	checkpointDuckDB(t)
	runSQLiteRetention(context.Background(), 3)
	last, lastBlocks := size(), usedBlocks(t)
	t.Logf("file %d -> %d -> %d MiB, used blocks %d -> %d", full>>20, first>>20, last>>20, fullBlocks, lastBlocks)
	if first > full*3/4 {
		t.Errorf("file went from %d to %d bytes after the flood expired, want its free end cut off", full, first)
	}
	// About one of twelve row groups survives. Index and metadata placement can
	// leave free blocks before the last live block, so check usage more tightly.
	if lastBlocks > fullBlocks/8 {
		t.Errorf("used blocks went from %d to %d, want at most one eighth still in use", fullBlocks, lastBlocks)
	}
	if last > full/4 {
		t.Errorf("file went from %d to %d bytes, want it to shrink with the stored spans", full, last)
	}
	if n := queryInt(t, "SELECT COUNT(*) FROM duckdb_settings() WHERE name = 'experimental_metadata_reuse' AND value = 'true'"); n != 1 {
		t.Error("metadata reuse is still off after the pass")
	}
	if n := spanCount(t); n != duckDBRowGroupRows+100 {
		t.Errorf("%d spans left, want %d", n, duckDBRowGroupRows+100)
	}
	if n := queryInt(t, "SELECT COUNT(*) FROM spans_v2 WHERE recorded_at < now()::TIMESTAMP - INTERVAL 3 DAY"); n != 0 {
		t.Errorf("%d expired spans survived the flood", n)
	}
	assertSpansIndex(t)
}

func TestDuckDBRetention_FileShrinksInOnePassWithoutNewSpans(t *testing.T) {
	path := openDuckDBLikeTheServer(t)
	for range 4 {
		storeSpans(t, 2*duckDBRowGroupRows, 2)
	}
	storeSpans(t, duckDBRowGroupRows/2, 2)
	storeSpans(t, 1000, 0)
	checkpointDuckDB(t)
	// Dead rows next to live ones, as an earlier pass leaves them.
	if _, err := db.TelemetryDB.Exec("DELETE FROM spans_v2 WHERE rowid >= ? AND rowid < ?", 8*duckDBRowGroupRows, 8*duckDBRowGroupRows+1000); err != nil {
		t.Fatal(err)
	}
	checkpointDuckDB(t)
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}

	runSQLiteRetention(context.Background(), 1)

	after, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("file %d MB -> %d MB", before.Size()>>20, after.Size()>>20)
	if after.Size() > before.Size()/10 {
		t.Errorf("file went from %d to %d bytes, want nothing to hold its end", before.Size(), after.Size())
	}
	if n := spanCount(t); n != 1000 {
		t.Errorf("%d spans left, want 1000", n)
	}
	assertSpansIndex(t)
}
func TestDuckDBRetention_FileShrinksAfterAnUpgradeDuringAFlood(t *testing.T) {
	path := openDuckDBLikeTheServer(t)
	checkpointDuckDB(t)
	for range 6 {
		storeSpans(t, 2*duckDBRowGroupRows, 2)
	}
	checkpointDuckDB(t)
	if _, err := db.TelemetryDB.Exec("INSERT INTO schema_migrations (version) VALUES ('9998_upgrade')"); err != nil {
		t.Fatal(err)
	}
	checkpointDuckDB(t)
	applied := queryInt(t, "SELECT COUNT(*) FROM schema_migrations")
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	for range 3 {
		storeSpans(t, 100, 0)
		runSQLiteRetention(context.Background(), 1)
	}
	after, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("file %d MB -> %d MB", before.Size()>>20, after.Size()>>20)
	if after.Size() > before.Size()/10 {
		t.Errorf("file went from %d to %d bytes, want nothing to hold its end", before.Size(), after.Size())
	}

	if n := queryInt(t, "SELECT COUNT(*) FROM schema_migrations"); n != applied {
		t.Errorf("%d applied migrations left, want %d", n, applied)
	}
	if _, err := db.TelemetryDB.Exec("INSERT INTO schema_migrations (version) VALUES ('9998_upgrade')"); err == nil {
		t.Error("the moved table lost its primary key")
	}
	if err := migrations.Run("sqlite"); err != nil {
		t.Errorf("migrations after the move: %v", err)
	}
}

func TestDuckDBRetention_DeletedSpansLeaveTheMemoryBudget(t *testing.T) {
	for name, expired := range map[string]int{"space freed": 2 * duckDBRowGroupRows, "only deleted": 100_000} {
		t.Run(name, func(t *testing.T) {
			detect := memlimit.Detect
			memlimit.Detect = func() memlimit.Memory { return memlimit.Memory{Bytes: 512 << 20, Limited: true} }
			t.Cleanup(func() { memlimit.Detect = detect })
			openDuckDBWithLimit(t, "")
			limit := func() (limit string) {
				if err := db.TelemetryDB.QueryRow("SELECT current_setting('memory_limit')").Scan(&limit); err != nil {
					t.Fatal(err)
				}
				return limit
			}
			if err := db.ReserveDuckDBSpans(t.Context(), 2_950_000); err != nil {
				t.Fatal(err)
			}
			before := limit()
			storeSpans(t, expired, 2)
			runSQLiteRetention(t.Context(), 1)
			if n := spanCount(t); n != 0 {
				t.Errorf("%d spans left, want 0", n)
			}
			if err := db.ReserveDuckDBSpans(t.Context(), 100_000); err != nil {
				t.Fatal(err)
			}
			if after := limit(); after != before {
				t.Errorf("memory limit went from %s to %s, want the deleted spans to make room for the new ones", before, after)
			}
		})
	}
}

func waitForDuckDB(t *testing.T, what string, done func() bool) {
	t.Helper()
	for deadline := time.Now().Add(20 * time.Second); !done(); time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
	}
}

func waitForReservedPool(t *testing.T) {
	t.Helper()
	waitForDuckDB(t, "the pass to take the pool", func() bool {
		stats := db.TelemetryDB.Stats()
		return stats.InUse == stats.MaxOpenConnections
	})
}

func TestDuckDBRetention_IngestCanRaiseTheMemoryLimitDuringAPass(t *testing.T) {
	detect := memlimit.Detect
	memlimit.Detect = func() memlimit.Memory { return memlimit.Memory{Bytes: 512 << 20, Limited: true} }
	t.Cleanup(func() { memlimit.Detect = detect })
	openDuckDBWithLimit(t, "")
	// The next batch has to raise the limit: half of the memory holds the index of 2.98 million spans.
	if err := db.ReserveDuckDBSpans(t.Context(), 2_950_000); err != nil {
		t.Fatal(err)
	}
	storeSpans(t, 2*duckDBRowGroupRows, 2)

	// Holding the gate stops the pass between taking the pool and deleting.
	db.TelemetryIngestGate.RLock()
	openGate := sync.OnceFunc(db.TelemetryIngestGate.RUnlock)
	defer openGate()
	pass := make(chan struct{})
	go func() {
		defer close(pass)
		runSQLiteRetention(context.Background(), 1)
	}()
	waitForReservedPool(t)
	waiting := db.TelemetryDB.Stats().WaitCount
	reserved := make(chan error, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		reserved <- db.ReserveDuckDBSpans(ctx, 100_000)
	}()
	waitForDuckDB(t, "the batch to wait for a connection", func() bool { return db.TelemetryDB.Stats().WaitCount > waiting })
	openGate()

	if err := <-reserved; err != nil {
		t.Errorf("the batch and the pass waited for each other: %v", err)
	}
	<-pass
	if n := spanCount(t); n != 0 {
		t.Errorf("%d spans left, want 0", n)
	}
	assertSpansIndex(t)
}

func pruneBehindAppender(t *testing.T) (context.CancelFunc, func(), <-chan error) {
	t.Helper()
	openDuckDBLikeTheServer(t)
	storeSpans(t, duckDBRowGroupRows, 2)
	storeSpans(t, 10, 0)
	checkpointDuckDB(t)

	db.TelemetryIngestGate.RLock()
	finishAppend := sync.OnceFunc(db.TelemetryIngestGate.RUnlock)
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan error, 1)
	go func() {
		defer close(done)
		done <- pruneDuckDBSpans(ctx, time.Now().UTC().AddDate(0, 0, -1).Format(time.RFC3339Nano))
	}()
	t.Cleanup(func() {
		cancel()
		finishAppend()
		<-done
	})
	waitForReservedPool(t)
	return cancel, finishAppend, done
}

func TestDuckDBRetention_RestoresIndexBeforeQueuedReads(t *testing.T) {
	_, finishAppend, done := pruneBehindAppender(t)
	stats := db.TelemetryDB.Stats()
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	readers := make(chan *sql.Row, stats.MaxOpenConnections)
	var wg sync.WaitGroup
	defer wg.Wait()
	defer cancel()
	for range cap(readers) {
		wg.Go(func() {
			readers <- db.TelemetryDB.QueryRowContext(ctx, "SELECT COUNT(*) FROM duckdb_indexes() WHERE index_name = 'idx_spans_v2_trace_key'")
		})
	}
	waitForDuckDB(t, "all readers to queue", func() bool {
		return db.TelemetryDB.Stats().WaitCount >= stats.WaitCount+int64(cap(readers))
	})
	finishAppend()
	wg.Wait()

	// Each row holds a connection until Scan. Neither the index rebuild nor
	// an unrelated appender should be waiting for us to release one.
	writeCtx, stop := context.WithTimeout(t.Context(), 2*time.Second)
	defer stop()
	logs := []models.LogRecord{{Id: uuid.New(), ProjectId: uuid.New(), Timestamp: time.Now().UTC(), Body: "live"}}
	if err := telemetry.LogRecordRepository.InsertAsync(writeCtx, logs); err != nil {
		t.Errorf("log write with all readers active: %v", err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Error(err)
		}
	case <-time.After(2 * time.Second):
		t.Error("retention waited for another connection after releasing the pool")
	}
	for range cap(readers) {
		var count int
		if err := (<-readers).Scan(&count); err != nil || count != 1 {
			t.Errorf("queued reader saw %d trace_key indexes, want 1 (%v)", count, err)
		}
	}
	if n := queryInt(t, "SELECT COUNT(*) FROM log_records"); n != 1 {
		t.Errorf("stored %d log records, want 1", n)
	}
}

func TestDuckDBRetention_RestoresIndexOnDeleteError(t *testing.T) {
	openDuckDBLikeTheServer(t)
	storeSpans(t, 10, 0)
	conn, resume, err := pauseDuckDBTelemetry(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	_, err = compactDuckDBSpans(t.Context(), conn, "invalid timestamp")
	resume()
	if err == nil {
		t.Fatal("expected the delete to reject an invalid cutoff")
	}
	assertSpansIndex(t)
	if n := spanCount(t); n != 10 {
		t.Errorf("failed deletion left %d spans, want 10", n)
	}
}

func TestDuckDBRetention_CancelWhileWaitingForAppender(t *testing.T) {
	cancel, _, done := pruneBehindAppender(t)
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("got %v, want cancellation", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("cancelled retention still waiting for the appender")
	}
	if n := db.TelemetryDB.Stats().InUse; n != 0 {
		t.Fatalf("cancelled retention still holds %d connections", n)
	}
	if n := spanCount(t); n != duckDBRowGroupRows+10 {
		t.Fatalf("cancelled pass changed the span count to %d", n)
	}
	assertSpansIndex(t)
}

func TestDuckDBRetention_BusyAppenderDefersOnlyCompaction(t *testing.T) {
	prevWait := poolWait
	poolWait = 200 * time.Millisecond
	t.Cleanup(func() { poolWait = prevWait })
	_, finishAppend, done := pruneBehindAppender(t)
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("retention did not time out waiting for the appender")
	}
	if n := spanCount(t); n != 10 {
		t.Fatalf("%d spans left, want 10 after the delete-only pass", n)
	}
	oid := spansIndexOID(t)
	finishAppend()
	runSQLiteRetention(t.Context(), 1)
	if spansIndexOID(t) == oid {
		t.Error("did not retry compaction after the appender finished")
	}
}

func TestDuckDBRetention_MovedMigrationsSurviveACrash(t *testing.T) {
	path := openDuckDBLikeTheServer(t)
	storeSpans(t, 2*duckDBRowGroupRows, 0)
	checkpointDuckDB(t)
	if _, err := db.TelemetryDB.Exec("DELETE FROM spans_v2; DROP INDEX idx_spans_v2_trace_key"); err != nil {
		t.Fatal(err)
	}
	checkpointDuckDB(t)
	applied := queryInt(t, "SELECT COUNT(*) FROM schema_migrations")
	const migrationOID = "SELECT table_oid FROM duckdb_tables() WHERE table_name = 'schema_migrations'"
	before := queryInt(t, migrationOID)
	reclaimTelemetryDisk(t.Context())
	if queryInt(t, migrationOID) != before {
		t.Fatal("idle maintenance recreated schema_migrations")
	}
	block := queryInt(t, "SELECT MAX(block_id) FROM pragma_storage_info('schema_migrations')")
	conn, err := db.TelemetryDB.Conn(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	err = moveDuckDBMigrations(t.Context(), conn)
	conn.Close()
	if err != nil {
		t.Fatal(err)
	}
	if got := queryInt(t, "SELECT COALESCE(MAX(block_id), -1) FROM pragma_storage_info('schema_migrations')"); got == block {
		t.Fatalf("schema_migrations is still in block %d", block)
	}

	crashed := filepath.Join(t.TempDir(), "crashed.duckdb")
	for _, suffix := range []string{"", ".wal"} {
		content, err := os.ReadFile(path + suffix)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(crashed+suffix, content, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	replayed, err := sql.Open("duckdb", crashed)
	if err != nil {
		t.Fatal(err)
	}
	defer replayed.Close()
	var n int64
	if err := replayed.QueryRow("SELECT COUNT(*) FROM schema_migrations").Scan(&n); err != nil || n != applied {
		t.Errorf("%d applied migrations after the crash, want %d (%v)", n, applied, err)
	}
}

func TestDuckDBRetention_FewExpiredSpansKeepTheIndex(t *testing.T) {
	openDuckDBLikeTheServer(t)
	storeSpans(t, 50, 2)
	storeSpans(t, 1000, 0)
	oid := spansIndexOID(t)

	runSQLiteRetention(context.Background(), 1)

	if n := spanCount(t); n != 1000 {
		t.Errorf("%d spans left, want 1000", n)
	}
	if spansIndexOID(t) != oid {
		t.Error("the index was rebuilt for 50 rows")
	}
}

func TestDuckDBRetention_BusyPoolLeavesTheSpaceToTheNextPass(t *testing.T) {
	openDuckDBLikeTheServer(t)
	storeSpans(t, 3*duckDBRowGroupRows, 2)
	storeSpans(t, 1000, 0)
	checkpointDuckDB(t)
	blocks := usedBlocks(t)
	prevWait := poolWait
	poolWait = 200 * time.Millisecond
	t.Cleanup(func() { poolWait = prevWait })

	busy, err := db.TelemetryDB.Conn(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	tx, err := busy.BeginTx(context.Background(), nil)
	if err != nil {
		t.Fatal(err)
	}
	var n int64
	if err := tx.QueryRow("SELECT COUNT(*) FROM spans_v2").Scan(&n); err != nil {
		t.Fatal(err)
	}
	runSQLiteRetention(context.Background(), 1)
	if n := spanCount(t); n != 1000 {
		t.Errorf("%d spans left, want 1000", n)
	}
	assertSpansIndex(t)
	tx.Rollback()
	busy.Close()

	runSQLiteRetention(context.Background(), 1)
	if after := usedBlocks(t); after > blocks/10 {
		t.Errorf("used blocks went from %d to %d, want the second pass to free them", blocks, after)
	}
	assertSpansIndex(t)
}

func TestDuckDBRetention_RestoresAMissingIndexAtStartup(t *testing.T) {
	openDuckDBLikeTheServer(t)
	if _, err := db.TelemetryDB.Exec(dropSpansIndex); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := startSQLiteRetention(ctx, 0, "test")
	assertSpansIndex(t)
	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("startup retention pass did not finish before the fixture closed")
	}
}

func TestDuckDBRetention_RebuildsAMissingIndexOnASmallPass(t *testing.T) {
	openDuckDBLikeTheServer(t)
	storeSpans(t, 100, 2)
	storeSpans(t, 10, 0)
	if _, err := db.TelemetryDB.Exec(dropSpansIndex); err != nil {
		t.Fatal(err)
	}
	runSQLiteRetention(context.Background(), 1)
	if n := spanCount(t); n != 10 {
		t.Errorf("%d spans left, want 10", n)
	}
	assertSpansIndex(t)
}

func TestDuckDBRetention_LosesNoSpansUnderLoad(t *testing.T) {
	openDuckDBLikeTheServer(t)
	for range 4 {
		storeSpans(t, 2*duckDBRowGroupRows, 2)
	}
	checkpointDuckDB(t)
	blocks := usedBlocks(t)

	var stored, failed, reads atomic.Int64
	stop := make(chan struct{})
	var wg sync.WaitGroup
	loop := func(fn func()) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				select {
				case <-stop:
					return
				default:
					fn()
				}
			}
		}()
	}
	for range 4 {
		loop(func() {
			spans := make([]models.OtelSpan, 100)
			project := uuid.New()
			for i := range spans {
				id := uuid.New()
				spans[i] = models.OtelSpan{Span: models.Span{ProjectId: project, TraceId: hex.EncodeToString(id[:]), SpanId: hex.EncodeToString(id[8:]), Name: "live", RecordedAt: time.Now().UTC(), StartTime: time.Now().UTC()}}
			}
			rejected, err := telemetry.OtelSpanRepository.InsertAsync(context.Background(), spans)
			if err != nil || rejected > 0 {
				failed.Add(1)
				t.Logf("insert: rejected=%d err=%v", rejected, err)
				return
			}
			stored.Add(int64(len(spans)))
		})
	}
	for range 2 {
		loop(func() {
			var n int64
			if err := db.TelemetryDB.QueryRow("SELECT COUNT(DISTINCT name) FROM spans_v2").Scan(&n); err != nil {
				failed.Add(1)
				t.Logf("read: %v", err)
			}
			reads.Add(1)
		})
	}
	time.Sleep(300 * time.Millisecond)
	runSQLiteRetention(context.Background(), 1)
	time.Sleep(300 * time.Millisecond)
	close(stop)
	wg.Wait()

	t.Logf("%d spans stored and %d reads during the pass, used blocks %d -> %d", stored.Load(), reads.Load(), blocks, usedBlocks(t))
	if failed.Load() > 0 {
		t.Errorf("%d inserts or reads failed during retention", failed.Load())
	}
	if n := spanCount(t); n != stored.Load() {
		t.Errorf("%d spans in the table, %d were accepted", n, stored.Load())
	}
	if after := usedBlocks(t); after > blocks/2 {
		t.Errorf("used blocks went from %d to %d under load, want the expired spans' blocks free", blocks, after)
	}
	assertSpansIndex(t)
}
