package db

import (
	"context"
	"database/sql"
	"fmt"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db/dbtrace"

	_ "github.com/lib/pq"
	"github.com/tracewayapp/lit/v2"
)

var DB *sql.DB          // PostgreSQL-replacement: relational/config data (transactional)
var TelemetryDB *sql.DB // ClickHouse-replacement: append-only telemetry data (non-transactional)
var Driver lit.Driver = lit.PostgreSQL

var telemetryIsDuckDB bool

func IsSQLite() bool {
	return Driver == lit.SQLite
}

// Init opens the main (transactional) database selected by the transactional_* build axis, then
// the telemetry database selected by the telemetry_* build axis.
func Init() error {
	if err := initMainDB(); err != nil {
		return err
	}
	return initTelemetryDB()
}

func IsDuckDBTelemetry() bool {
	return telemetryIsDuckDB
}

func initPostgres() error {
	connStr := postgresConnectionString()

	db, err := dbtrace.Open("postgres", connStr, dbtrace.Options{System: "postgresql", Namespace: "main"})
	if err != nil {
		return fmt.Errorf("failed to open postgres connection: %w", err)
	}

	if err := db.Ping(); err != nil {
		return fmt.Errorf("failed to ping postgres: %w", err)
	}

	db.SetMaxOpenConns(25)
	db.SetMaxIdleConns(25)

	DB = db
	Driver = lit.PostgreSQL

	return nil
}

func postgresConnectionString() string {
	cfg := config.Config
	port := cfg.PostgresPort
	sslMode := cfg.PostgresSSLMode

	if sslMode == "" {
		sslMode = "disable"
	}
	if port == "" {
		port = "5432"
	}

	return fmt.Sprintf(
		"host=%s port=%s user=%s password=%s dbname=%s sslmode=%s",
		cfg.PostgresHost, port, cfg.PostgresUsername, cfg.PostgresPassword, cfg.PostgresDatabase, sslMode,
	)
}

func GetDB() *sql.DB {
	return DB
}

const TransactionContextKey = "dbTx"

func GetTx(ctx context.Context) *sql.Tx {
	if tx, ok := ctx.Value(TransactionContextKey).(*sql.Tx); ok {
		return tx
	}
	return nil
}

type ctxKey struct{}

func ContextWithTx(ctx context.Context, tx *sql.Tx) context.Context {
	return context.WithValue(ctx, ctxKey{}, tx)
}

func QueryerFromContext(ctx context.Context) interface {
	QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error)
	QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row
} {
	if tx, ok := ctx.Value(ctxKey{}).(*sql.Tx); ok && tx != nil {
		return tx
	}
	return DB
}

func ExecuteTransaction[T any](f func(tx *sql.Tx) (T, error)) (T, error) {
	return ExecuteTransactionContext(context.Background(), f)
}

// Cancelling ctx does not roll the transaction back; ctx only lends its span.
func ExecuteTransactionContext[T any](ctx context.Context, f func(tx *sql.Tx) (T, error)) (T, error) {
	tx, err := DB.BeginTx(context.WithoutCancel(ctx), nil)

	if err != nil {
		var zero T
		return zero, err
	}

	defer func() {
		if r := recover(); r != nil {
			tx.Rollback()
			panic(r)
		}
	}()

	result, err := f(tx)

	if err != nil {
		tx.Rollback()
		var zero T
		return zero, err
	}

	if err := tx.Commit(); err != nil {
		var zero T
		return zero, err
	}

	return result, nil
}

// SavepointRetry runs fn in a savepoint of tx, up to attempts times, and
// rolls the savepoint back after each failure. That undoes fn's writes and, on
// PostgreSQL, clears the aborted state a failed statement leaves, so the
// caller can carry on and commit what it did outside fn. failed is fn's last
// error once every attempt failed. err reports a failure of the savepoint
// statements themselves, after which tx can only be rolled back. name must be
// a constant SQL identifier.
func SavepointRetry(tx *sql.Tx, name string, attempts int, fn func() error) (failed error, err error) {
	for range max(attempts, 1) {
		if _, err := tx.Exec("SAVEPOINT " + name); err != nil {
			return nil, err
		}
		failed = fn()
		if failed != nil {
			if _, err := tx.Exec("ROLLBACK TO SAVEPOINT " + name); err != nil {
				return failed, err
			}
		}
		if _, err := tx.Exec("RELEASE SAVEPOINT " + name); err != nil {
			return failed, err
		}
		if failed == nil {
			return nil, nil
		}
	}
	return failed, nil
}
