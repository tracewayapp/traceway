//go:build telemetry_ch

package otelcontrollers

import (
	"context"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
)

const benchmarkStoreName = "clickhouse"

func setupBenchmarkStore(b *testing.B, tables map[string]int) func(string) (int, error) {
	b.Helper()
	addr := os.Getenv("TEST_CLICKHOUSE_SERVER")
	if addr == "" {
		b.Skip("set TEST_CLICKHOUSE_SERVER to a migrated test instance")
	}
	schema := os.Getenv("TEST_CLICKHOUSE_DATABASE")
	if schema == "" {
		schema = "traceway_test"
	}
	user := os.Getenv("TEST_CLICKHOUSE_USERNAME")
	if user == "" {
		user = "default"
	}
	opts := clickhouse.Options{
		Addr:            []string{addr},
		Auth:            clickhouse.Auth{Database: schema, Username: user, Password: os.Getenv("TEST_CLICKHOUSE_PASSWORD")},
		Compression:     &clickhouse.Compression{Method: clickhouse.CompressionLZ4},
		MaxOpenConns:    chdb.PoolSize,
		MaxIdleConns:    chdb.PoolSize,
		BlockBufferSize: 10,
	}
	admin, err := clickhouse.Open(&opts)
	if err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() { admin.Close() })
	// Each sample gets empty tables with the migrated schema and its own merge history.
	database := "tw_ingest_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	if err := admin.Exec(b.Context(), "CREATE DATABASE "+database); err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
		defer cancel()
		if err := admin.Exec(ctx, "DROP DATABASE "+database+" SYNC"); err != nil {
			b.Error(err)
		}
	})
	for table := range tables {
		if err := admin.Exec(b.Context(), "CREATE TABLE "+database+"."+table+" AS "+table); err != nil {
			b.Fatal(err)
		}
	}
	benchOpts := opts
	benchOpts.Auth.Database = database
	conn, err := clickhouse.Open(&benchOpts)
	if err != nil {
		b.Fatal(err)
	}
	previous := chdb.Conn
	chdb.Conn = conn
	b.Cleanup(func() {
		chdb.Conn = previous
		conn.Close()
	})
	config.Init(config.LoadFromEnv())
	return func(table string) (int, error) {
		var count uint64
		err := conn.QueryRow(b.Context(), "SELECT count() FROM "+table).Scan(&count)
		return int(count), err
	}
}
