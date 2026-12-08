//go:build telemetry_ch

package clickhouse

import (
	"errors"
	"os"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

// migratedDatabase is the database holding the migrated schema, as the pg+ch CI job sets it up.
func migratedDatabase(t *testing.T) string {
	t.Helper()
	if os.Getenv("TEST_CLICKHOUSE_SERVER") == "" {
		t.Skip("TEST_CLICKHOUSE_SERVER not set")
	}
	if database := os.Getenv("TEST_CLICKHOUSE_DATABASE"); database != "" {
		return database
	}
	return "traceway_test"
}

// SendBatch holds each insert to MaxPartitionsPerInsert partitions by the column
// and granularity declared in partitions.go. A declaration that drifts from the
// migrations would count the wrong partitions.
func TestInsertPartitionsMatchSchema(t *testing.T) {
	database := migratedDatabase(t)
	ctx, conn := scratchDatabase(t)
	for table, declared := range map[string]chdb.Partition{
		"ai_traces_v2":       aiTracesPartition,
		"endpoints_v2":       endpointsPartition,
		"exceptions_v2":      exceptionsPartition,
		"log_records":        logRecordsPartition,
		"metric_exemplars":   metricExemplarsPartition,
		"metric_histograms":  metricHistogramsPartition,
		"metric_points":      metricPointsPartition,
		"profiles":           profilesPartition,
		"profiling_samples":  profilingSamplesPartition,
		"session_recordings": sessionRecordingsPartition,
		"sessions":           sessionsPartition,
		"spans_v2":           spansPartition,
		"tasks_v2":           tasksPartition,
	} {
		var key string
		if err := conn.QueryRow(ctx, "SELECT partition_key FROM system.tables WHERE database = ? AND name = ?", database, table).Scan(&key); err != nil {
			t.Errorf("%s: %v", table, err)
			continue
		}
		want := "toYYYYMMDD(" + declared.Column + ")"
		if declared.Monthly {
			want = "toYYYYMM(" + declared.Column + ")"
		}
		if table == "log_records" {
			// Partitioned by a Date column the insert leaves to its default.
			var def string
			if err := conn.QueryRow(ctx, "SELECT default_expression FROM system.columns WHERE database = ? AND table = ? AND name = ?", database, table, key).Scan(&def); err != nil {
				t.Errorf("%s: %v", table, err)
				continue
			}
			key, want = def, "toDate("+declared.Column+")"
		}
		if key != want {
			t.Errorf("%s is partitioned by %s, but its inserts declare %s", table, key, want)
		}
	}
}

// One log request whose records fall on more days than ClickHouse allows in one
// insert is refused before anything is written, whether or not async inserts
// would have hidden ClickHouse's own check.
func TestLogInsertOverPartitionLimitWritesNothing(t *testing.T) {
	database := migratedDatabase(t)
	ctx, conn := scratchDatabase(t)
	// Without the retention TTL, which would drop these year-old rows as they are written.
	for _, stmt := range []string{"CREATE TABLE log_records AS " + database + ".log_records", "ALTER TABLE log_records REMOVE TTL"} {
		if err := conn.Exec(ctx, stmt); err != nil {
			t.Fatalf("%s: %v", stmt, err)
		}
	}
	previous := chdb.Conn
	chdb.Conn = conn
	t.Cleanup(func() { chdb.Conn = previous })

	project := uuid.New()
	first := time.Now().UTC().AddDate(-1, 0, 0)
	records := func(days int) []models.LogRecord {
		out := make([]models.LogRecord, days)
		for i := range out {
			out[i] = models.LogRecord{Id: uuid.New(), ProjectId: project, Timestamp: first.AddDate(0, 0, i), Body: "line"}
		}
		return out
	}
	count := func() uint64 {
		var n uint64
		if err := conn.QueryRow(ctx, "SELECT count() FROM log_records WHERE project_id = ?", project).Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}

	repo := &logRecordRepository{}
	if err := repo.InsertAsync(ctx, records(chdb.MaxPartitionsPerInsert+1)); !errors.Is(err, chdb.ErrTooManyPartitions) {
		t.Fatalf("records on %d days: got %v, want chdb.ErrTooManyPartitions", chdb.MaxPartitionsPerInsert+1, err)
	}
	if n := count(); n != 0 {
		t.Fatalf("a refused insert wrote %d rows", n)
	}
	if err := repo.InsertAsync(ctx, records(chdb.MaxPartitionsPerInsert)); err != nil {
		t.Fatalf("records on %d days: %v", chdb.MaxPartitionsPerInsert, err)
	}
	if n := count(); n != chdb.MaxPartitionsPerInsert {
		t.Fatalf("rows: got %d, want %d", n, chdb.MaxPartitionsPerInsert)
	}
}
