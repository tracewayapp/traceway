//go:build transactional_pg && telemetry_ch

package migrations

import (
	"database/sql"
	"embed"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
)

//go:embed testdata/extension/*.sql
var testExtensionFS embed.FS

// An atomic extension takes the lock that also guards the ClickHouse migrations.
func TestRunFinishesWithAnAtomicExtension(t *testing.T) {
	password := os.Getenv("TEST_POSTGRES_PASSWORD")
	clickhouse := os.Getenv("TEST_CLICKHOUSE_SERVER")
	if password == "" || clickhouse == "" {
		t.Skip("TEST_POSTGRES_PASSWORD or TEST_CLICKHOUSE_SERVER is not set")
	}
	env := func(name, fallback string) string {
		if value := os.Getenv(name); value != "" {
			return value
		}
		return fallback
	}
	name := "migrations_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	previous, extensions := config.Config, ExtensionPostgresMigrations
	config.Config = &config.Cfg{
		PostgresHost: env("TEST_POSTGRES_HOST", "localhost"), PostgresPort: env("TEST_POSTGRES_PORT", "5432"),
		PostgresUsername: os.Getenv("TEST_POSTGRES_USERNAME"), PostgresPassword: password, PostgresDatabase: os.Getenv("TEST_POSTGRES_DATABASE"),
		ClickhouseServer: clickhouse, ClickhouseUsername: env("TEST_CLICKHOUSE_USERNAME", "default"),
		ClickhousePassword: os.Getenv("TEST_CLICKHOUSE_PASSWORD"), ClickhouseDatabase: name, ClickhouseTLS: "false",
	}
	params := url.Values{"username": {config.Config.ClickhouseUsername}, "password": {config.Config.ClickhousePassword}}
	for _, store := range []struct{ driver, dsn, drop string }{
		{"postgres", postgresURL(), " WITH (FORCE)"},
		{"clickhouse", "clickhouse://" + clickhouse + "?" + params.Encode(), " SYNC"},
	} {
		admin, err := sql.Open(store.driver, store.dsn)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := admin.Exec("CREATE DATABASE " + name); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if _, err := admin.Exec("DROP DATABASE " + name + store.drop); err != nil {
				t.Errorf("clean up: %v", err)
			}
			admin.Close()
		})
	}
	config.Config.PostgresDatabase = name
	ExtensionPostgresMigrations = []ExtensionMigration{{Source: testExtensionFS, Path: "testdata/extension", Table: "schema_migrations_test", Atomic: true}}
	t.Cleanup(func() { config.Config, ExtensionPostgresMigrations = previous, extensions })

	done := make(chan error, 1)
	go func() { done <- Run("postgres") }()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Minute):
		t.Fatal("the migrations wait for themselves")
	}
}
