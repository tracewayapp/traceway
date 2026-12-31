//go:build telemetry_duckdb

package retention

import (
	"context"
	"database/sql"
	"encoding/hex"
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
	t.Logf("file %d MB, %d MB once the flood expired, %d MB once the rows after it did", full>>20, first>>20, size()>>20)
	if first > full*3/4 {
		t.Errorf("file went from %d to %d bytes after the flood expired, want its free end cut off", full, first)
	}
	if last := size(); last > full/5 {
		t.Errorf("file went from %d to %d bytes, want it to shrink with the stored spans", full, last)
	}
	if n := queryInt(t, "SELECT COUNT(*) FROM duckdb_settings() WHERE name = 'experimental_metadata_reuse' AND value = 'true'"); n != 1 {
		t.Error("metadata reuse is still off after the pass")
	}
	if n := spanCount(t); n != duckDBRowGroupRows+100 {
		t.Errorf("%d spans left, want %d", n, duckDBRowGroupRows+100)
	}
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
	waitFor := func(what string, done func() bool) {
		t.Helper()
		for deadline := time.Now().Add(20 * time.Second); !done(); time.Sleep(time.Millisecond) {
			if time.Now().After(deadline) {
				t.Fatalf("timed out waiting for %s", what)
			}
		}
	}

	// Holding the gate stops the pass between taking the pool and deleting.
	db.TelemetryIngestGate.RLock()
	openGate := sync.OnceFunc(db.TelemetryIngestGate.RUnlock)
	defer openGate()
	pass := make(chan struct{})
	go func() {
		defer close(pass)
		runSQLiteRetention(context.Background(), 1)
	}()
	waitFor("the pass to take the pool", func() bool {
		stats := db.TelemetryDB.Stats()
		return stats.InUse == stats.MaxOpenConnections
	})
	waiting := db.TelemetryDB.Stats().WaitCount
	reserved := make(chan error, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		reserved <- db.ReserveDuckDBSpans(ctx, 100_000)
	}()
	waitFor("the batch to wait for a connection", func() bool { return db.TelemetryDB.Stats().WaitCount > waiting })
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

func TestDuckDBRetention_MovedMigrationsSurviveACrash(t *testing.T) {
	path := openDuckDBLikeTheServer(t)
	storeSpans(t, 2*duckDBRowGroupRows, 0)
	checkpointDuckDB(t)
	if _, err := db.TelemetryDB.Exec("DELETE FROM spans_v2; DROP INDEX idx_spans_v2_trace_key"); err != nil {
		t.Fatal(err)
	}
	checkpointDuckDB(t)
	applied := queryInt(t, "SELECT COUNT(*) FROM schema_migrations")
	block := queryInt(t, "SELECT MAX(block_id) FROM pragma_storage_info('schema_migrations')")
	if err := moveDuckDBMigrations(context.Background()); err != nil {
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
	oid := queryInt(t, "SELECT index_oid FROM duckdb_indexes() WHERE index_name = 'idx_spans_v2_trace_key'")

	runSQLiteRetention(context.Background(), 1)

	if n := spanCount(t); n != 1000 {
		t.Errorf("%d spans left, want 1000", n)
	}
	if got := queryInt(t, "SELECT index_oid FROM duckdb_indexes() WHERE index_name = 'idx_spans_v2_trace_key'"); got != oid {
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
