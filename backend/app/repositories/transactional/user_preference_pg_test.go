//go:build transactional_pg

package transactional

import (
	"database/sql"
	"net/url"
	"os"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

// The upsert names its conflict target, which only a unique index on exactly those columns satisfies.
func TestUserPreferenceUpsertPostgres(t *testing.T) {
	host := os.Getenv("TEST_POSTGRES_HOST")
	if host == "" {
		t.Skip("TEST_POSTGRES_HOST not set")
	}
	params := url.Values{"host": {host}, "sslmode": {"disable"}}
	if port := os.Getenv("TEST_POSTGRES_PORT"); port != "" {
		params.Set("port", port)
	}
	dsn := url.URL{Scheme: "postgres", User: url.UserPassword(os.Getenv("TEST_POSTGRES_USERNAME"), os.Getenv("TEST_POSTGRES_PASSWORD")), Path: "/" + os.Getenv("TEST_POSTGRES_DATABASE"), RawQuery: params.Encode()}
	conn, err := sql.Open("postgres", dsn.String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	db.Driver = lit.PostgreSQL
	models.Init(db.Driver)
	tx, err := conn.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()

	user, err := UserRepository.Create(tx, "prefs-"+uuid.NewString()+"@example.com", "Prefs", "x")
	if err != nil {
		t.Fatal(err)
	}
	other, err := UserRepository.Create(tx, "prefs-"+uuid.NewString()+"@example.com", "Other", "x")
	if err != nil {
		t.Fatal(err)
	}
	if found, err := UserPreferenceRepository.Find(tx, user.Id, "span_viewer"); err != nil || found != nil {
		t.Fatalf("before any save: got %v, %v, want nothing", found, err)
	}
	first := time.Now().UTC().Truncate(time.Microsecond)
	if err := UserPreferenceRepository.Upsert(tx, user.Id, "span_viewer", `{"layout":"tree"}`, first); err != nil {
		t.Fatal(err)
	}
	second := first.Add(time.Minute)
	if err := UserPreferenceRepository.Upsert(tx, user.Id, "span_viewer", `{"layout":"flame"}`, second); err != nil {
		t.Fatal(err)
	}
	found, err := UserPreferenceRepository.Find(tx, user.Id, "span_viewer")
	if err != nil || found == nil {
		t.Fatalf("after two saves: got %v, %v", found, err)
	}
	if found.Value != `{"layout":"flame"}` || !found.UpdatedAt.Equal(second) {
		t.Errorf("stored %q at %v, want the second save at %v", found.Value, found.UpdatedAt, second)
	}
	var rows int
	if err := tx.QueryRow("SELECT COUNT(*) FROM user_preferences WHERE user_id = $1", user.Id).Scan(&rows); err != nil || rows != 1 {
		t.Errorf("rows for the user = %d, %v, want one", rows, err)
	}
	if found, err := UserPreferenceRepository.Find(tx, other.Id, "span_viewer"); err != nil || found != nil {
		t.Errorf("another user sees %v, %v, want nothing", found, err)
	}
}
