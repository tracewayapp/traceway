//go:build telemetry_ch

package controllers

import (
	"context"
	"os"
	"testing"

	ch "github.com/ClickHouse/clickhouse-go/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
)

// clickhouse-go refuses a UInt64 for an int64, and the health check skips what it cannot read.
func TestDeepHealthCountsParts(t *testing.T) {
	server := os.Getenv("TEST_CLICKHOUSE_SERVER")
	if server == "" {
		t.Skip("TEST_CLICKHOUSE_SERVER not set")
	}
	user := os.Getenv("TEST_CLICKHOUSE_USERNAME")
	if user == "" {
		user = "default"
	}
	conn, err := ch.Open(&ch.Options{Addr: []string{server}, Auth: ch.Auth{Database: "default", Username: user, Password: os.Getenv("TEST_CLICKHOUSE_PASSWORD")}})
	if err != nil {
		t.Fatal(err)
	}
	previous := chdb.Conn
	chdb.Conn = conn
	t.Cleanup(func() {
		chdb.Conn = previous
		conn.Close()
	})
	ctx := context.Background()
	for _, statement := range []string{
		"CREATE TABLE IF NOT EXISTS health_deep_parts (n UInt64) ENGINE = MergeTree ORDER BY n",
		"INSERT INTO health_deep_parts VALUES (1)",
	} {
		if err := conn.Exec(ctx, statement); err != nil {
			t.Fatal(err)
		}
	}
	t.Cleanup(func() { _ = conn.Exec(context.Background(), "DROP TABLE IF EXISTS health_deep_parts") })
	_ = conn.Exec(ctx, "SELECT no_such_column")

	health := fetchCHHealth(ctx)
	if health.PartsCount == 0 || len(health.PartsByTable) == 0 {
		t.Fatalf("no parts counted: %+v", health)
	}
	if len(health.ErrorsRecent) == 0 {
		t.Fatalf("no server errors listed: %+v", health)
	}
}
