//go:build !transactional_pg

package db_test

import (
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/db/dbtrace"
	_ "modernc.org/sqlite"
)

func TestSavepointRetrySQLite(t *testing.T) {
	conn, err := dbtrace.Open("sqlite", ":memory:", dbtrace.Options{System: "sqlite", Namespace: "main"})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetMaxOpenConns(1)
	exerciseSavepointRetry(t, conn)
}
