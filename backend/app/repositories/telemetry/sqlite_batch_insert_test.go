//go:build !telemetry_ch && !telemetry_duckdb

package telemetry

import (
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func TestSQLiteLogBatchRollsBackEarlierStatements(t *testing.T) {
	setupTestDB(t)
	if _, err := db.TelemetryDB.Exec("CREATE UNIQUE INDEX test_log_id ON log_records(id)"); err != nil {
		t.Fatal(err)
	}
	project := uuid.New()
	records := make([]models.LogRecord, 257)
	for i := range records {
		records[i] = makeLogRecord(project, 9, "received", time.Now().UTC())
	}
	records[len(records)-1].Id = records[0].Id
	if err := LogRecordRepository.InsertAsync(t.Context(), records); err == nil {
		t.Fatal("expected duplicate log id at end of batch to fail")
	}
	if n := moveOverRowCount(t, "log_records"); n != 0 {
		t.Fatalf("failed insert left %d rows behind", n)
	}
	records[len(records)-1].Id = uuid.New()
	if err := LogRecordRepository.InsertAsync(t.Context(), records); err != nil {
		t.Fatal(err)
	}
	if n := moveOverRowCount(t, "log_records"); n != int64(len(records)) {
		t.Fatalf("retry stored %d rows, want %d", n, len(records))
	}
}
