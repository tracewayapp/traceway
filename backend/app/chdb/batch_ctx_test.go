//go:build telemetry_ch

package chdb

import (
	"context"
	"fmt"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2"
	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
)

func TestAsyncInsertFromEnv(t *testing.T) {
	defer func(d bool) { AsyncInsertDefault = d }(AsyncInsertDefault)
	for _, tc := range []struct {
		env      string
		fallback bool
		want     bool
	}{
		{env: "", fallback: false, want: false},
		{env: "", fallback: true, want: true},
		{env: "1", fallback: false, want: true},
		{env: "0", fallback: true, want: false},
		{env: "true", fallback: false, want: true},
		{env: "yes", fallback: true, want: true},
	} {
		t.Setenv("CH_ASYNC_INSERT", tc.env)
		AsyncInsertDefault = tc.fallback
		if got := asyncInsertFromEnv(); got != tc.want {
			t.Errorf("CH_ASYNC_INSERT=%q with default %v: got %v, want %v", tc.env, tc.fallback, got, tc.want)
		}
	}
}

// A burst of one-row inserts, the shape of an exporter that sends one span per
// request. Merges are stopped so the part count shows what the inserts made.
func TestSendBatchBurstParts(t *testing.T) {
	const inserts = 200
	for _, tc := range []struct {
		name     string
		async    bool
		maxParts int
	}{
		{name: "sync makes a part per insert", async: false, maxParts: inserts},
		{name: "async batches the burst", async: true, maxParts: inserts / 10},
	} {
		t.Run(tc.name, func(t *testing.T) {
			table := liveTestTable(t, 128)
			withAsyncInsert(t, tc.async)

			today := time.Now().UTC()
			if err := sendConcurrently(table, inserts, func(int) time.Time { return today }); err != nil {
				t.Fatal(err)
			}

			rows, parts := tableStats(t, table)
			if rows != inserts {
				t.Errorf("rows readable after every Send returned: got %d, want %d", rows, inserts)
			}
			if parts > tc.maxParts {
				t.Errorf("active parts: got %d, want at most %d", parts, tc.maxParts)
			}
			if !tc.async && parts != inserts {
				t.Errorf("sync control: got %d parts, want one per insert (%d)", parts, inserts)
			}
			t.Logf("%d inserts made %d parts", inserts, parts)
		})
	}
}

// Each request stays within max_partitions_per_insert_block, but one async
// flush can hold many requests' rows. A flush over the limit must not fail
// every request in it.
func TestSendBatchAsyncFlushOverPartitionLimit(t *testing.T) {
	const inserts = 120
	table := liveTestTable(t, inserts)
	withAsyncInsert(t, true)

	first := time.Now().UTC().AddDate(0, 0, -inserts)
	if err := sendConcurrently(table, inserts, func(i int) time.Time { return first.AddDate(0, 0, i) }); err != nil {
		t.Fatal(err)
	}
	if rows, _ := tableStats(t, table); rows != inserts {
		t.Errorf("rows: got %d, want %d", rows, inserts)
	}
}

func withAsyncInsert(t *testing.T, on bool) {
	prev := asyncInsertEnabled
	asyncInsertEnabled = func() bool { return on }
	t.Cleanup(func() { asyncInsertEnabled = prev })
}

// liveTestTable points Conn at TEST_CLICKHOUSE_SERVER with a pool of conns and
// creates a throwaway daily-partitioned table whose merges are stopped.
func liveTestTable(t *testing.T, conns int) string {
	t.Helper()
	server := os.Getenv("TEST_CLICKHOUSE_SERVER")
	if server == "" {
		t.Skip("TEST_CLICKHOUSE_SERVER not set, skipping ClickHouse tests")
	}
	database := os.Getenv("TEST_CLICKHOUSE_DATABASE")
	if database == "" {
		database = "traceway_test"
	}
	username := os.Getenv("TEST_CLICKHOUSE_USERNAME")
	if username == "" {
		username = "default"
	}
	conn, err := clickhouse.Open(&clickhouse.Options{
		Addr:         []string{server},
		Auth:         clickhouse.Auth{Database: database, Username: username, Password: os.Getenv("TEST_CLICKHOUSE_PASSWORD")},
		MaxOpenConns: conns,
		MaxIdleConns: conns,
	})
	if err != nil {
		t.Fatalf("connect to ClickHouse: %v", err)
	}
	prev := Conn
	Conn = conn

	ctx := context.Background()
	table := fmt.Sprintf("chdb_burst_test_%d", time.Now().UnixNano())
	for _, stmt := range []string{
		"CREATE TABLE " + table + " (recorded_at DateTime, n UInt32) ENGINE = MergeTree PARTITION BY toYYYYMMDD(recorded_at) ORDER BY n",
		"SYSTEM STOP MERGES " + table,
	} {
		if err := conn.Exec(ctx, stmt); err != nil {
			t.Fatalf("%s: %v", stmt, err)
		}
	}
	t.Cleanup(func() {
		_ = conn.Exec(ctx, "DROP TABLE IF EXISTS "+table)
		Conn = prev
		conn.Close()
	})
	return table
}

func sendConcurrently(table string, inserts int, at func(int) time.Time) error {
	errs := make(chan error, inserts)
	var wg sync.WaitGroup
	for i := range inserts {
		wg.Go(func() {
			errs <- SendBatch(context.Background(), "INSERT INTO "+table+" (recorded_at, n)", func(b driver.Batch) error {
				return b.Append(at(i), uint32(i))
			})
		})
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			return err
		}
	}
	return nil
}

func tableStats(t *testing.T, table string) (rows, parts int) {
	t.Helper()
	var r, p uint64
	ctx := context.Background()
	if err := Conn.QueryRow(ctx, "SELECT count() FROM "+table).Scan(&r); err != nil {
		t.Fatal(err)
	}
	if err := Conn.QueryRow(ctx, "SELECT count() FROM system.parts WHERE database = currentDatabase() AND table = ? AND active", table).Scan(&p); err != nil {
		t.Fatal(err)
	}
	return int(r), int(p)
}
