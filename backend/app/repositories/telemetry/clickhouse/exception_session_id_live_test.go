//go:build telemetry_ch

package clickhouse

import (
	"context"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	ch "github.com/ClickHouse/clickhouse-go/v2"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
)

// The issue page and the single-exception endpoint read the occurrence's
// session_id from the row FindByHash or FindById already loaded, instead of a
// separate lookup by id with no recorded_at bound. Both must return it.
// Uses an isolated database on a local server; no PostgreSQL or production data is needed.
func TestExceptionOccurrencesCarrySessionIdLive(t *testing.T) {
	addr := os.Getenv("TRACEWAY_QUERY_TEST_ADDR")
	if addr == "" {
		t.Skip("TRACEWAY_QUERY_TEST_ADDR not set")
	}
	host, _, err := net.SplitHostPort(addr)
	if err != nil || (host != "localhost" && !net.ParseIP(host).IsLoopback()) {
		t.Fatal("TRACEWAY_QUERY_TEST_ADDR must be a loopback address")
	}
	ctx := context.Background()
	database := "traceway_exception_session_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	admin, err := ch.Open(&ch.Options{Addr: []string{addr}})
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	if err := admin.Exec(ctx, "CREATE DATABASE "+database); err != nil {
		t.Fatal(err)
	}
	defer func() {
		if err := admin.Exec(ctx, "DROP DATABASE "+database+" SYNC"); err != nil {
			t.Error(err)
		}
	}()
	conn, err := ch.Open(&ch.Options{Addr: []string{addr}, Auth: ch.Auth{Database: database}})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	previous := chdb.Conn
	chdb.Conn = conn
	defer func() { chdb.Conn = previous }()
	for _, migration := range []string{"0089_create_exceptions_v2.up.sql", "0098_clean_exceptions_v2_identity.up.sql"} {
		schema, err := os.ReadFile(filepath.Join("../../../migrations/ch", migration))
		if err != nil {
			t.Fatal(err)
		}
		if err := conn.Exec(ctx, string(schema)); err != nil {
			t.Fatal(err)
		}
	}

	project := uuid.New()
	session := uuid.New()
	withSession, withoutSession := uuid.New(), uuid.New()
	hash := "438a13de924d2777"
	newer := time.Date(2026, 11, 29, 18, 18, 59, 0, time.UTC)
	older := newer.Add(-72 * time.Hour) // another daily partition
	insert := `INSERT INTO exceptions_v2 (id, project_id, exception_hash, stack_trace, recorded_at, session_id) VALUES (?, ?, ?, ?, ?, ?)`
	if err := conn.Exec(ctx, insert, withSession, project, hash, "boom\nmain()", newer, &session); err != nil {
		t.Fatal(err)
	}
	if err := conn.Exec(ctx, insert, withoutSession, project, hash, "boom\nmain()", older, nil); err != nil {
		t.Fatal(err)
	}

	group, occurrences, total, err := ExceptionStackTraceRepository.FindByHash(ctx, project, hash, 1, 10)
	if err != nil {
		t.Fatal(err)
	}
	if group == nil || total != 2 || len(occurrences) != 2 {
		t.Fatalf("FindByHash = group %v, total %d, %d occurrences; want a group of 2", group, total, len(occurrences))
	}
	if occurrences[0].Id != withSession || occurrences[0].SessionId == nil || *occurrences[0].SessionId != session {
		t.Fatalf("newest occurrence = %s with session %v; want %s with session %s", occurrences[0].Id, occurrences[0].SessionId, withSession, session)
	}
	if occurrences[1].SessionId != nil {
		t.Fatalf("occurrence without a session got session %s", *occurrences[1].SessionId)
	}

	for _, recordedAt := range []*time.Time{&newer, nil} {
		exception, err := ExceptionStackTraceRepository.FindById(ctx, project, withSession, recordedAt)
		if err != nil {
			t.Fatal(err)
		}
		if exception == nil || exception.SessionId == nil || *exception.SessionId != session {
			t.Fatalf("FindById(recordedAt=%v) = %+v; want session %s", recordedAt, exception, session)
		}
	}
	exception, err := ExceptionStackTraceRepository.FindById(ctx, project, withoutSession, &older)
	if err != nil {
		t.Fatal(err)
	}
	if exception == nil || exception.SessionId != nil {
		t.Fatalf("FindById of an occurrence without a session = %+v; want no session", exception)
	}
}
