//go:build transactional_pg

package dbtest

import (
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func SetupPostgres(t *testing.T, migrationsDir string) {
	t.Helper()
	password := os.Getenv("TEST_POSTGRES_PASSWORD")
	if password == "" {
		t.Skip("TEST_POSTGRES_PASSWORD is not set")
	}
	host := os.Getenv("TEST_POSTGRES_HOST")
	if host == "" {
		host = "localhost"
	}
	base := fmt.Sprintf("host=%s user=%s password=%s dbname=%s sslmode=disable", host, os.Getenv("TEST_POSTGRES_USERNAME"), password, os.Getenv("TEST_POSTGRES_DATABASE"))
	if port := os.Getenv("TEST_POSTGRES_PORT"); port != "" {
		base += " port=" + port
	}
	admin, err := sql.Open("postgres", base)
	if err != nil {
		t.Fatal(err)
	}
	schema := "test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	if _, err := admin.Exec("CREATE SCHEMA " + schema); err != nil {
		t.Fatal(err)
	}
	conn, err := sql.Open("postgres", base+" search_path="+schema)
	if err != nil {
		t.Fatal(err)
	}
	previousDB, previousDriver, previousConfig := db.DB, db.Driver, config.Config
	t.Cleanup(func() {
		conn.Close()
		_, _ = admin.Exec("DROP SCHEMA " + schema + " CASCADE")
		admin.Close()
		db.DB, db.Driver, config.Config = previousDB, previousDriver, previousConfig
	})

	files, err := filepath.Glob(filepath.Join(migrationsDir, "*.up.sql"))
	if err != nil || len(files) == 0 {
		t.Fatalf("no Postgres migrations found: %v", err)
	}
	sort.Strings(files)
	for _, file := range files {
		migration, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := conn.Exec(string(migration)); err != nil {
			t.Fatalf("%s: %v", filepath.Base(file), err)
		}
	}
	db.DB, db.Driver = conn, lit.PostgreSQL
	config.Init(&config.Cfg{})
	models.Init(db.Driver)
}
