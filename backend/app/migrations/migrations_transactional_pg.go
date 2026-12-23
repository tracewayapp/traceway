//go:build transactional_pg

package migrations

import (
	"database/sql"
	"embed"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/url"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"

	"github.com/golang-migrate/migrate/v4"
	migratePg "github.com/golang-migrate/migrate/v4/database/postgres"
	"github.com/golang-migrate/migrate/v4/source"
	"github.com/golang-migrate/migrate/v4/source/iofs"
	"github.com/lib/pq"
)

//go:embed pg/*.sql
var migrationsPgFS embed.FS

func runMigrationsPostgres(connStr string) error {
	db, err := sql.Open("postgres", connStr)
	if err != nil {
		return fmt.Errorf("failed to open postgres for migrations: %w", err)
	}
	defer db.Close()

	source, err := iofs.New(migrationsPgFS, "pg")
	if err != nil {
		return fmt.Errorf("failed to create migration source: %w", err)
	}

	driver, err := migratePg.WithInstance(db, &migratePg.Config{})
	if err != nil {
		return fmt.Errorf("failed to create migration driver: %w", err)
	}

	m, err := migrate.NewWithInstance("iofs", source, "postgres", driver)
	if err != nil {
		return fmt.Errorf("failed to create migrate instance: %w", err)
	}

	m.Log = migrateLogger{store: "postgres"}

	deferIndex := false
	if KeepPostgresRollback {
		version, dirty, err := m.Version()
		if err == nil && !dirty && version == 183 {
			// A later migration, including a required schema change, must
			// never be suppressed by this compatibility exception.
			_, nextErr := source.Next(184)
			_, indexErr := fs.Stat(migrationsPgFS, "pg/0184_create_refresh_tokens_user_idx.up.sql")
			deferIndex = indexErr == nil && errors.Is(nextErr, fs.ErrNotExist)
		}
	}
	if !deferIndex {
		if err := m.Up(); err != nil && err != migrate.ErrNoChange {
			return fmt.Errorf("postgres migration failed: %w", err)
		}
	}

	for _, ext := range ExtensionPostgresMigrations {
		if err := runExtensionMigrations(db, ext); err != nil {
			return fmt.Errorf("extension migration failed: %w", err)
		}
	}

	return nil
}

func runExtensionMigrations(db *sql.DB, ext ExtensionMigration) error {
	source, err := iofs.New(ext.Source, ext.Path)
	if err != nil {
		return fmt.Errorf("failed to create extension migration source: %w", err)
	}

	tableName := ext.Table
	if tableName == "" {
		tableName = "schema_migrations_ext"
	}
	if ext.Atomic {
		return runAtomicExtension(db, source, tableName)
	}

	driver, err := migratePg.WithInstance(db, &migratePg.Config{
		MigrationsTable: tableName,
	})
	if err != nil {
		return fmt.Errorf("failed to create extension migration driver: %w", err)
	}

	m, err := migrate.NewWithInstance("iofs", source, "postgres", driver)
	if err != nil {
		return fmt.Errorf("failed to create extension migrate instance: %w", err)
	}

	m.Log = migrateLogger{store: "postgres extension " + tableName}

	if err := m.Up(); err != nil && err != migrate.ErrNoChange {
		return fmt.Errorf("extension postgres migration failed: %w", err)
	}

	return nil
}

func runAtomicExtension(db *sql.DB, files source.Driver, name string) error {
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// The normal driver commits a dirty marker before executing each
	// statement, including on first install.
	if _, err := tx.Exec(takeMigrationLock); err != nil {
		return err
	}
	table := pq.QuoteIdentifier(name)
	if _, err := tx.Exec("CREATE TABLE IF NOT EXISTS " + table + " (version bigint PRIMARY KEY, dirty boolean NOT NULL)"); err != nil {
		return err
	}
	var applied uint
	var clean bool
	if err := tx.QueryRow("SELECT COALESCE(MAX(version),0), COUNT(*) <= 1 AND COALESCE(bool_and(version > 0 AND NOT dirty),true) FROM "+table).Scan(&applied, &clean); err != nil {
		return err
	}
	if !clean {
		return fmt.Errorf("incomplete or inconsistent migration history in %s", name)
	}
	version, err := files.First()
	for err == nil && version < applied {
		version, err = files.Next(version)
	}
	if applied != 0 {
		if err != nil || version != applied {
			return fmt.Errorf("%s version %d is unknown to this binary", name, applied)
		}
		version, err = files.Next(version)
	}
	latest := applied
	for err == nil {
		file, _, openErr := files.ReadUp(version)
		if openErr != nil {
			return openErr
		}
		sqlText, readErr := io.ReadAll(file)
		file.Close()
		if readErr != nil {
			return readErr
		}
		if _, err := tx.Exec(string(sqlText)); err != nil {
			return fmt.Errorf("%s migration %d: %w", name, version, err)
		}
		latest = version
		version, err = files.Next(version)
	}
	if !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	if latest != applied {
		if _, err := tx.Exec("DELETE FROM " + table); err != nil {
			return err
		}
		if _, err := tx.Exec("INSERT INTO "+table+" (version,dirty) VALUES ($1,false)", latest); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// Shared with the Rust migrator.
const takeMigrationLock = "SELECT pg_advisory_xact_lock(824737010)"

// ClickHouse has no lock of its own: two servers starting together would both
// apply a migration, and the second one fails and may leave the ledger dirty.
func lockTelemetryMigrations() (func(), error) {
	conn, err := sql.Open("postgres", postgresURL())
	if err != nil {
		return nil, err
	}
	tx, err := conn.Begin()
	if err == nil {
		_, err = tx.Exec(takeMigrationLock)
	}
	if err != nil {
		conn.Close()
		return nil, fmt.Errorf("lock migrations in postgres: %w", err)
	}
	return func() {
		_ = tx.Rollback()
		conn.Close()
	}, nil
}

func runMainDBMigrations(dbType string) error {
	if dbType == "sqlite" {
		if err := runMigrationsOn(db.DB, migrationsSqliteFS, "sqlite", "schema_migrations", sqliteTrackingDDL); err != nil {
			return fmt.Errorf("sqlite migrations failed: %w", err)
		}
		return nil
	}

	if err := runMigrationsPostgres(postgresURL()); err != nil {
		return fmt.Errorf("postgres migrations failed: %w", err)
	}

	return nil
}

func postgresURL() string {
	cfg := config.Config

	pgPort := cfg.PostgresPort
	pgSSLMode := cfg.PostgresSSLMode

	if pgSSLMode == "" {
		pgSSLMode = "disable"
	}
	if pgPort == "" {
		pgPort = "5432"
	}

	return fmt.Sprintf("postgres://%s:%s@%s:%s/%s?sslmode=%s",
		url.QueryEscape(cfg.PostgresUsername), url.QueryEscape(cfg.PostgresPassword), cfg.PostgresHost, pgPort, cfg.PostgresDatabase, pgSSLMode)
}
