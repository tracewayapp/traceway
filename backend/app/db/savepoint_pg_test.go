//go:build transactional_pg

package db_test

import (
	"net/url"
	"os"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/db/dbtrace"
)

func TestSavepointRetryPostgres(t *testing.T) {
	host := os.Getenv("TEST_POSTGRES_HOST")
	if host == "" {
		t.Skip("TEST_POSTGRES_HOST not set")
	}
	params := url.Values{"host": {host}, "sslmode": {"disable"}}
	if port := os.Getenv("TEST_POSTGRES_PORT"); port != "" {
		params.Set("port", port)
	}
	dsn := url.URL{Scheme: "postgres", User: url.UserPassword(os.Getenv("TEST_POSTGRES_USERNAME"), os.Getenv("TEST_POSTGRES_PASSWORD")), Path: "/" + os.Getenv("TEST_POSTGRES_DATABASE"), RawQuery: params.Encode()}
	conn, err := dbtrace.Open("postgres", dsn.String(), dbtrace.Options{System: "postgresql", Namespace: "main"})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	exerciseSavepointRetry(t, conn)
}
