//go:build telemetry_ch

package chdb

import (
	"context"
	"crypto/tls"
	"fmt"
	"strings"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2"
	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db/dbtrace"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

const PoolSize = 64

// With async inserts on, an insert keeps its connection until ClickHouse flushes
// the batch it joined, so the pool sets how fast a burst drains. Inserts that
// wait together share one flush, so a bigger pool adds throughput without adding
// parts. Synchronous inserts keep PoolSize: each writes its own part, and more of
// them at once pile parts up faster.
func poolSize() int {
	if asyncInsertEnabled() {
		return max(PoolSize, AsyncInsertPoolSize)
	}
	return PoolSize
}

type ChConn interface {
	Query(ctx context.Context, query string, args ...any) (driver.Rows, error)
	QueryRow(ctx context.Context, query string, args ...any) driver.Row
	PrepareBatch(ctx context.Context, query string, opts ...driver.PrepareBatchOption) (driver.Batch, error)
	Exec(ctx context.Context, query string, args ...any) error
	Stats() driver.Stats
}

var Conn ChConn

func Init() error {
	return initExternal()
}

func initExternal() error {
	cfg := config.Config
	tlsConfig := &tls.Config{}

	clickhouseServer := cfg.ClickhouseServer
	clickhouseDatabase := cfg.ClickhouseDatabase
	clickhouseUsername := cfg.ClickhouseUsername
	clickhousePassword := cfg.ClickhousePassword
	clickhouseTls := cfg.ClickhouseTLS
	pool := poolSize()

	if clickhouseTls == "false" {
		tlsConfig = nil
	}

	conn, err := clickhouse.Open(&clickhouse.Options{
		Addr: []string{clickhouseServer},
		Auth: clickhouse.Auth{
			Database: clickhouseDatabase,
			Username: clickhouseUsername,
			Password: clickhousePassword,
		},
		TLS:   tlsConfig,
		Debug: false,
		Debugf: func(format string, v ...interface{}) {
			msg := fmt.Sprintf(format, v...)

			if strings.Contains(msg, "[prepare batch]") || strings.Contains(msg, "[send query]") {
				fmt.Println("CLICKHOUSE: ", msg[strings.LastIndex(msg, "["):])
			}
		},
		Settings: clickhouse.Settings{
			"max_execution_time": 60,
		},
		Compression: &clickhouse.Compression{
			Method: clickhouse.CompressionLZ4,
		},
		DialTimeout:  time.Duration(10) * time.Second,
		MaxOpenConns: pool,
		MaxIdleConns: pool,
		// Cloud load balancers silently drop TCP connections idle for about
		// 350s, and the pool cannot see that until a query reads EOF. Retiring
		// connections before then keeps a dead one from ever being handed out.
		ConnMaxLifetime:  5 * time.Minute,
		ConnOpenStrategy: clickhouse.ConnOpenInOrder,
		BlockBufferSize:  10,
	})

	if err != nil {
		return err
	}

	Conn = conn
	if traceway.Enabled() {
		Conn = tracedConn{inner: conn, opts: dbtrace.Options{System: "clickhouse", Namespace: clickhouseDatabase}}
	}

	return nil
}
