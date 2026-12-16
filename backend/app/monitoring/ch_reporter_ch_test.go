//go:build telemetry_ch

package monitoring

import (
	"context"
	"fmt"
	"math"
	"os"
	"testing"
	"time"

	ch "github.com/ClickHouse/clickhouse-go/v2"
	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
)

// useTestClickHouse points chdb.Conn at TEST_CLICKHOUSE_SERVER for one test.
func useTestClickHouse(t *testing.T) driver.Conn {
	t.Helper()
	server := os.Getenv("TEST_CLICKHOUSE_SERVER")
	if server == "" {
		t.Skip("TEST_CLICKHOUSE_SERVER not set")
	}
	auth := ch.Auth{Database: "default", Username: os.Getenv("TEST_CLICKHOUSE_USERNAME"), Password: os.Getenv("TEST_CLICKHOUSE_PASSWORD")}
	if auth.Username == "" {
		auth.Username = "default"
	}
	conn, err := ch.Open(&ch.Options{Addr: []string{server}, Auth: auth})
	if err != nil {
		t.Fatal(err)
	}
	previous := chdb.Conn
	chdb.Conn = conn
	t.Cleanup(func() {
		chdb.Conn = previous
		conn.Close()
	})
	return conn
}

func TestReadEventCountersNamesTheServerAndSeesInserts(t *testing.T) {
	conn := useTestClickHouse(t)
	ctx := context.Background()
	table := fmt.Sprintf("monitoring_event_counters_%d", time.Now().UnixNano())
	if err := conn.Exec(ctx, "CREATE TABLE "+table+" (n UInt64) ENGINE = Memory"); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Exec(context.Background(), "DROP TABLE IF EXISTS "+table) })

	host, before, err := readEventCounters(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if host == "" {
		t.Fatal("no host name read with the counters")
	}
	if err := conn.Exec(ctx, "INSERT INTO "+table+" SELECT number FROM numbers(3)"); err != nil {
		t.Fatal(err)
	}
	againHost, after, err := readEventCounters(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if againHost != host {
		t.Fatalf("one server answered as %q and then %q", host, againHost)
	}
	if after.insertedRows < before.insertedRows+3 {
		t.Fatalf("InsertedRows went from %d to %d after inserting 3 rows", before.insertedRows, after.insertedRows)
	}
}

func TestReadRunningQueriesSeesALongReadAndNotItself(t *testing.T) {
	conn := useTestClickHouse(t)
	ctx := context.Background()
	idle, err := readRunningQueries(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if idle["read"].count != 0 || idle["insert"].count != 0 {
		t.Fatalf("an idle server reports running queries: %+v", idle)
	}

	slow, cancel := context.WithCancel(ctx)
	defer cancel()
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = conn.Exec(slow, "SELECT sleepEachRow(0.5) FROM numbers(8) FORMAT Null SETTINGS max_block_size = 1")
	}()

	deadline := time.Now().Add(3 * time.Second)
	for {
		busy, err := readRunningQueries(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if busy["read"].count == 1 && busy["read"].longestSec > 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("the running read was not seen: %+v", busy)
		}
		time.Sleep(100 * time.Millisecond)
	}
	cancel()
	<-done
}

func TestReportableDiskSkipsObjectStorageAndTemporaryDisks(t *testing.T) {
	cases := []struct {
		name  string
		total uint64
		want  bool
	}{
		{"default", 106758647808, true},
		{"s3WithKeeperDisk", math.MaxUint64, false},
		{"__tmp_internal_103741877612681361758463906318952233856", 106758647808, false},
		{"empty", 0, false},
	}
	for _, c := range cases {
		if got := reportableDisk(c.name, c.total); got != c.want {
			t.Errorf("reportableDisk(%q, %d) = %v, want %v", c.name, c.total, got, c.want)
		}
	}
}
